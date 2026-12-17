package cl.inacap.alarmapescaiot

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

sealed class EstadoConexion {
    object Desconectado : EstadoConexion()
    object Escuchando : EstadoConexion()
    object Conectando : EstadoConexion()
    /** Enlace Bluetooth abierto, negociando la sesión segura (HELLO). */
    object Negociando : EstadoConexion()
    data class Conectado(val dispositivo: String) : EstadoConexion()
    /** Enlace perdido: se reintentará solo en [segundos] s (intento N°[intento]). */
    data class Reconectando(val intento: Int, val segundos: Int, val motivo: String) : EstadoConexion()
    data class Error(val mensaje: String) : EstadoConexion()
}

sealed class EstadoAlarma {
    object Reposo : EstadoAlarma()
    object Activa : EstadoAlarma()
    object Silenciada : EstadoAlarma()
}

data class DispositivoBt(val nombre: String, val direccion: String)

fun EstadoConexion.descripcion(): String = when (this) {
    is EstadoConexion.Desconectado -> "Desconectado"
    is EstadoConexion.Escuchando -> "Servidor activo: esperando a la Consola..."
    is EstadoConexion.Conectando -> "Conectando..."
    is EstadoConexion.Negociando -> "Enlace abierto: negociando sesión segura..."
    is EstadoConexion.Conectado -> "Conectado (cifrado v3): $dispositivo"
    is EstadoConexion.Reconectando ->
        if (segundos == 0) "En espera · $motivo" else "Reconectando en $segundos s (intento $intento) · $motivo"
    is EstadoConexion.Error -> "Error: $mensaje"
}

fun EstadoAlarma.descripcion(): String = when (this) {
    is EstadoAlarma.Reposo -> "Reposo"
    is EstadoAlarma.Activa -> "ALARMA ACTIVA"
    is EstadoAlarma.Silenciada -> "Silenciada (pique en curso)"
}

/**
 * Comunicación serial inalámbrica (Bluetooth SPP / RFCOMM) con el Nodo Caña.
 *
 * - Rol CONSOLA (cliente): se conecta al HC-05 del Arduino o al teléfono en modo Nodo.
 * - Rol NODO (servidor): el teléfono simula el nodo (plan de contingencia).
 *
 * Incluye: sesión segura (HELLO), latido PING/PONG, detección de enlace caído
 * y RECONEXIÓN AUTOMÁTICA con espera exponencial (1, 2, 4, 8, 15, 30 s).
 */
@SuppressLint("MissingPermission")
class BluetoothIoTManager(private val context: Context) {

    companion object {
        val UUID_SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val NOMBRE_SERVICIO = "AlarmaPescaIoT"
        const val PERIODO_PING_MS = 3000L       // latido de la Consola (ahorro: antes 2000)
        const val TIMEOUT_ENLACE_MS = 8000L     // sin tramas válidas => enlace caído
        const val TIMEOUT_HELLO_MS = 4000L
        const val MAX_HELLO = 3
        val ESPERAS_RECONEXION_S = intArrayOf(1, 2, 4, 8, 15, 30)
        private const val PREFS = "bt_iot"
        private const val ULTIMO_DISPOSITIVO = "ultimo_dispositivo"

        @Volatile private var instancia: BluetoothIoTManager? = null

        /**
         * Una sola instancia para toda la app: la conexión y su estado sobreviven a rotaciones de
         * pantalla, cambios de tema y al alternar entre pantallas (antes se creaba una por Activity).
         */
        fun obtener(context: Context): BluetoothIoTManager =
            instancia ?: synchronized(this) {
                instancia ?: BluetoothIoTManager(context.applicationContext).also { instancia = it }
            }
    }

    var estado by mutableStateOf<EstadoConexion>(EstadoConexion.Desconectado)
        private set
    /** Cantidad de reconexiones automáticas realizadas (se muestra en pantalla). */
    var reconexiones by mutableStateOf(0)
        private set

    var onTrama: (ResultadoTrama.Valida) -> Unit = {}
    var onRechazo: (String) -> Unit = {}
    /** true = sesión segura establecida; false = enlace perdido. */
    var onEnlace: (Boolean) -> Unit = {}

    private val adaptador: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val principal = Handler(Looper.getMainLooper())
    private val temporizador = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var servidor: BluetoothServerSocket? = null
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var salida: OutputStream? = null
    @Volatile private var ejecutor: ExecutorService? = null
    @Volatile private var sesionId = 0
    @Volatile private var mantener = false           // reconexión automática habilitada
    @Volatile private var ultimaRecepcionMs = System.currentTimeMillis()

    @Volatile private var rol = ProtocoloSeguro.DIR_APP
    @Volatile private var sesion = SesionSegura(ProtocoloSeguro.DIR_APP)
    private var ultimaDireccion: String? = null
    private var nombreRemoto = ""
    private var intento = 0
    private var tareaVigilancia: ScheduledFuture<*>? = null
    private var tareaReconexion: ScheduledFuture<*>? = null

    val conectado: Boolean get() = estado is EstadoConexion.Conectado

    // ---- Resiliencia: Bluetooth apagado / encendido por el usuario --------------------------
    // Si el Bluetooth se apaga no se gastan reintentos: se queda "en espera" y al encenderse
    // se reconecta de inmediato con la sesión segura nueva.
    private val receptorBluetooth = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_OFF -> principal.post {
                    if (mantener) {
                        tareaReconexion?.cancel(false)
                        val estabaConectado = estado is EstadoConexion.Conectado
                        liberarEnlace()
                        if (estabaConectado) onEnlace(false)
                        estado = EstadoConexion.Reconectando(intento, 0, "Bluetooth apagado: se reconectará al encenderlo")
                    }
                }
                BluetoothAdapter.STATE_ON -> principal.post {
                    if (mantener) {
                        intento = 0
                        abrir()
                    }
                }
            }
        }
    }

    init {
        try {
            ContextCompat.registerReceiver(
                context, receptorBluetooth,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) { }
    }

    /** Último dispositivo usado en modo Consola (se recuerda aunque se cierre la app). */
    fun ultimoDispositivoGuardado(): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(ULTIMO_DISPOSITIVO, null)

    /**
     * Al volver a la app (por ejemplo, tras una llamada o con la pantalla bloqueada): si la
     * conexión debía mantenerse y quedó en error o esperando, reintenta de inmediato.
     */
    fun reanudar() {
        if (!mantener) return
        if (estado is EstadoConexion.Reconectando || estado is EstadoConexion.Error) {
            tareaReconexion?.cancel(false)
            intento = 0
            abrir()
        }
    }

    fun dispositivosEmparejados(): List<DispositivoBt> {
        if (!SecurityISO27400.tienePermisos(context)) return emptyList()
        val emparejados = adaptador?.bondedDevices ?: return emptyList()
        return emparejados.map { DispositivoBt(it.name ?: "Sin nombre", it.address) }
    }

    fun msSinRespuesta(): Long = System.currentTimeMillis() - ultimaRecepcionMs

    /** Motivo por el que no se puede usar Bluetooth (o null si todo está bien). */
    fun problemaBluetooth(): String? = motivoNoOperable()

    /** @return null si se puede operar; si no, el motivo. */
    private fun motivoNoOperable(): String? {
        val ad = adaptador ?: return "Este equipo no tiene Bluetooth (el emulador no lo tiene: use un celular real)"
        if (!SecurityISO27400.tienePermisos(context)) return "Faltan permisos Bluetooth: concédalos y reintente"
        if (!ad.isEnabled) return "Bluetooth apagado: actívelo en Ajustes"
        return null
    }

    // ------------------------------------------------------------------ API pública

    /** Modo NODO (teléfono simulando la caña): servidor RFCOMM. */
    fun iniciarServidor() {
        cerrar()
        if (!ProtocoloSeguro.claveConfigurada) {
            estado = EstadoConexion.Error("Falta la clave del nodo: el ADMINISTRADOR debe ingresarla")
            return
        }
        rol = ProtocoloSeguro.DIR_NODO
        mantener = true
        intento = 0
        abrir()
    }

    /** Modo CONSOLA: cliente RFCOMM hacia el HC-05 o el teléfono-nodo. */
    fun conectarA(direccion: String) {
        cerrar()
        if (!ProtocoloSeguro.claveConfigurada) {
            estado = EstadoConexion.Error("Falta la clave del nodo: el ADMINISTRADOR debe ingresarla")
            return
        }
        rol = ProtocoloSeguro.DIR_APP
        ultimaDireccion = direccion
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(ULTIMO_DISPOSITIVO, direccion).apply()
        mantener = true
        intento = 0
        abrir()
    }

    /** Cierre pedido por el usuario: NO se reconecta. */
    fun cerrar() {
        mantener = false
        tareaReconexion?.cancel(false)
        tareaReconexion = null
        liberarEnlace()
        estado = EstadoConexion.Desconectado
    }

    /**
     * Cifra, firma y envía un mensaje. El sellado ocurre dentro del hilo de escritura para
     * que las secuencias salgan siempre en orden.
     * @return false si no hay sesión segura (el llamador puede guardar el dato en la cola).
     */
    fun enviar(tipo: String, valor: String): Boolean {
        val ej = ejecutor ?: return false
        val s = sesion
        if (!s.establecida) return false
        return try {
            ej.execute {
                val trama = s.sellar(tipo, valor) ?: return@execute
                escribirAhora(trama)
            }
            true
        } catch (e: RejectedExecutionException) {
            false
        }
    }

    // ------------------------------------------------------------------- interno

    private fun abrir() {
        val motivo = motivoNoOperable()
        if (motivo != null) {
            // Sin permisos no tiene sentido reintentar; con Bluetooth apagado sí (contingencia)
            if (adaptador != null && SecurityISO27400.tienePermisos(context) && mantener) {
                programarReconexion(motivo)
            } else {
                mantener = false
                estado = EstadoConexion.Error(motivo)
            }
            return
        }
        val ad = adaptador ?: return
        val id = ++sesionId
        sesion = SesionSegura(rol)

        if (rol == ProtocoloSeguro.DIR_NODO) {
            estado = EstadoConexion.Escuchando
            thread(name = "bt-servidor") {
                try {
                    val srv = ad.listenUsingRfcommWithServiceRecord(NOMBRE_SERVICIO, UUID_SPP)
                    servidor = srv
                    val cliente = srv.accept()
                    srv.close()
                    atenderEnlace(cliente, id)
                } catch (e: IOException) {
                    enlaceCaido(id, "Servidor detenido")
                }
            }
        } else {
            val direccion = ultimaDireccion ?: return
            estado = EstadoConexion.Conectando
            thread(name = "bt-cliente") {
                try {
                    ad.cancelDiscovery()
                    val remoto = ad.getRemoteDevice(direccion)
                    val s = conectarSocket(remoto)
                    atenderEnlace(s, id)
                } catch (e: Exception) {
                    enlaceCaido(id, "No se pudo conectar (${e.message ?: e.javaClass.simpleName})")
                }
            }
        }
    }

    /**
     * Algunos celulares no logran conectar con el HC-05 por la vía "segura" aunque esté
     * emparejado. Se prueban 3 formas en orden: segura, insegura y canal RFCOMM 1 directo.
     */
    private fun conectarSocket(remoto: android.bluetooth.BluetoothDevice): BluetoothSocket {
        var ultimoError: Exception? = null
        val intentos = listOf<() -> BluetoothSocket>(
            { remoto.createRfcommSocketToServiceRecord(UUID_SPP) },
            { remoto.createInsecureRfcommSocketToServiceRecord(UUID_SPP) },
            {
                val m = remoto.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                m.invoke(remoto, 1) as BluetoothSocket
            }
        )
        for (crear in intentos) {
            var s: BluetoothSocket? = null
            try {
                s = crear()
                socket = s
                s.connect()
                return s
            } catch (e: Exception) {
                ultimoError = e
                try { s?.close() } catch (x: IOException) { }
            }
        }
        throw ultimoError ?: IOException("No se pudo conectar")
    }

    private fun atenderEnlace(s: BluetoothSocket, id: Int) {
        if (id != sesionId) {
            try { s.close() } catch (e: IOException) { }
            return
        }
        socket = s
        salida = s.outputStream
        ejecutor = Executors.newSingleThreadExecutor()
        nombreRemoto = s.remoteDevice.name ?: s.remoteDevice.address
        ultimaRecepcionMs = System.currentTimeMillis()
        publicarEstado(id, EstadoConexion.Negociando)
        if (rol == ProtocoloSeguro.DIR_APP) enviarHello()
        iniciarVigilancia(id)

        try {
            val lector = BufferedReader(InputStreamReader(s.inputStream, Charsets.US_ASCII))
            while (id == sesionId) {
                val linea = lector.readLine() ?: break
                if (linea.length > ProtocoloSeguro.MAX_TRAMA + 2) continue   // descarta basura larga
                procesarLinea(linea, id)
            }
        } catch (e: IOException) {
            // enlace roto (fuera de alcance, nodo apagado, Bluetooth desactivado...)
        } finally {
            try { s.close() } catch (e: IOException) { }
        }
        enlaceCaido(id, "Enlace perdido")
    }

    @Volatile private var helloEnviadoMs = 0L
    @Volatile private var hellosEnviados = 0

    private fun enviarHello() {
        val ej = ejecutor ?: return
        helloEnviadoMs = System.currentTimeMillis()
        hellosEnviados++
        val s = sesion
        try { ej.execute { escribirAhora(s.iniciarHello()) } } catch (e: RejectedExecutionException) { }
    }

    /** Tarea cada 1 s: reintento de HELLO, latido PING y detección de enlace muerto. */
    private fun iniciarVigilancia(id: Int) {
        hellosEnviados = if (rol == ProtocoloSeguro.DIR_APP) 1 else 0
        var ultimoPing = 0L
        tareaVigilancia?.cancel(false)
        tareaVigilancia = temporizador.scheduleWithFixedDelay(Runnable {
            if (id != sesionId) return@Runnable
            val ahora = System.currentTimeMillis()
            val s = sesion
            if (rol == ProtocoloSeguro.DIR_APP && !s.establecida) {
                if (ahora - helloEnviadoMs > TIMEOUT_HELLO_MS) {
                    if (hellosEnviados >= MAX_HELLO) forzarCierre() else enviarHello()
                }
            } else if (s.establecida) {
                if (rol == ProtocoloSeguro.DIR_APP && ahora - ultimoPing >= PERIODO_PING_MS) {
                    enviar("PING", "1")
                    ultimoPing = ahora
                }
                if (ahora - ultimaRecepcionMs > TIMEOUT_ENLACE_MS) forzarCierre()
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun procesarLinea(linea: String, id: Int) {
        when (val r = sesion.recibir(linea)) {
            is Recepcion.Datos -> {
                ultimaRecepcionMs = System.currentTimeMillis()
                if (r.trama.tipo == "PING") enviar("PONG", "1")
                principal.post { if (id == sesionId) onTrama(r.trama) }
            }
            is Recepcion.Rechazo -> principal.post { if (id == sesionId) onRechazo(r.motivo) }
            is Recepcion.HelloRecibido -> {           // rol NODO
                ultimaRecepcionMs = System.currentTimeMillis()
                escribirEnCola(r.respuesta)
                sesionLista(id)
            }
            is Recepcion.SesionEstablecida -> {       // rol CONSOLA
                ultimaRecepcionMs = System.currentTimeMillis()
                sesionLista(id)
            }
        }
    }

    private fun sesionLista(id: Int) {
        principal.post {
            if (id != sesionId) return@post
            intento = 0
            estado = EstadoConexion.Conectado(nombreRemoto)
            onEnlace(true)
        }
    }

    private fun escribirEnCola(trama: String) {
        try { ejecutor?.execute { escribirAhora(trama) } } catch (e: RejectedExecutionException) { }
    }

    private fun escribirAhora(trama: String) {
        try {
            salida?.write((trama + "\n").toByteArray(Charsets.US_ASCII))
            salida?.flush()
        } catch (e: IOException) {
            // el lector detecta el fallo y dispara la reconexión
        }
    }

    /** Cierra el socket: el hilo lector termina y llama a [enlaceCaido]. */
    private fun forzarCierre() {
        try { socket?.close() } catch (e: IOException) { }
    }

    private fun enlaceCaido(id: Int, motivo: String) {
        principal.post {
            if (id != sesionId) return@post
            val estabaConectado = estado is EstadoConexion.Conectado
            liberarEnlace()
            if (estabaConectado) onEnlace(false)
            if (mantener) programarReconexion(motivo) else estado = EstadoConexion.Error(motivo)
        }
    }

    private fun programarReconexion(motivo: String) {
        val espera = ESPERAS_RECONEXION_S[minOf(intento, ESPERAS_RECONEXION_S.size - 1)]
        intento++
        reconexiones++
        estado = EstadoConexion.Reconectando(intento, espera, motivo)
        tareaReconexion?.cancel(false)
        tareaReconexion = temporizador.schedule(Runnable {
            principal.post { if (mantener) abrir() }
        }, espera.toLong(), TimeUnit.SECONDS)
    }

    private fun publicarEstado(id: Int, nuevo: EstadoConexion) {
        principal.post { if (id == sesionId) estado = nuevo }
    }

    private fun liberarEnlace() {
        sesionId++
        tareaVigilancia?.cancel(false)
        tareaVigilancia = null
        try { servidor?.close() } catch (e: IOException) { }
        try { socket?.close() } catch (e: IOException) { }
        ejecutor?.shutdown()
        servidor = null
        socket = null
        salida = null
        ejecutor = null
        sesion.reiniciar()
    }
}
