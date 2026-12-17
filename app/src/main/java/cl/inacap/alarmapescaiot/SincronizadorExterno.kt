package cl.inacap.alarmapescaiot

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sincroniza la cola local (tabla cola_sync) con un almacenamiento externo vía HTTPS (POST JSON).
 *
 * Flujo store-and-forward:
 *   Arduino (cola RAM) --BT--> App (SQLite cola_sync) --HTTPS--> almacenamiento externo
 *
 * - Solo se borra de la cola lo que el servidor confirma con HTTP 2xx.
 * - Solo se aceptan URL https:// (cifrado en tránsito, ISO/IEC 27001 A.8.24).
 * - El usuario viaja seudonimizado (ver SecurityISO27400.seudonimo).
 *
 * Destinos de prueba: Firebase Realtime Database (https://<proyecto>-default-rtdb.firebaseio.com/eventos.json)
 * o https://webhook.site/<id> para ver lo que llega.
 */
object SincronizadorExterno {

    private const val PREFS = "sync_externo"
    private const val KEY_URL = "url"
    private const val KEY_ULTIMO = "ultimo_resultado"
    const val LOTE = 50
    private const val KEY_FALLOS = "fallos_seguidos"
    private const val KEY_PROXIMO = "proximo_intento_ms"

    /** Espera creciente entre reintentos automáticos tras fallos: 30 s, 1, 2, 5 y 15 min. */
    private val ESPERAS_S = longArrayOf(30, 60, 120, 300, 900)

    /** Evita que la sincronización manual, la periódica y la de "volvió la red" corran a la vez. */
    private val candado = Mutex()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun fallosSeguidos(context: Context): Int = prefs(context).getInt(KEY_FALLOS, 0)

    /** Segundos que faltan para el próximo reintento automático (0 = puede intentar ya). */
    fun segundosParaReintento(context: Context): Long =
        ((prefs(context).getLong(KEY_PROXIMO, 0L) - System.currentTimeMillis()) / 1000).coerceAtLeast(0)

    /** Resumen del estado pendiente, para mostrarlo en pantalla. */
    fun resumenPendientes(context: Context): String {
        val pendientes = DatabaseHelper(context).contarPendientesSync()
        if (pendientes == 0) return "Sin registros pendientes"
        val fallos = fallosSeguidos(context)
        val espera = segundosParaReintento(context)
        return when {
            enCurso -> "Pendientes: $pendientes · sincronizando..."
            fallos > 0 && espera > 0 -> "Pendientes: $pendientes · $fallos fallo(s) seguidos · reintento automático en $espera s"
            else -> "Pendientes: $pendientes · se enviarán en el próximo ciclo (máx. 60 s)"
        }
    }

    @Volatile var enCurso = false
        private set

    private fun registrarFallo(context: Context): Long {
        val fallos = fallosSeguidos(context) + 1
        val espera = ESPERAS_S[minOf(fallos - 1, ESPERAS_S.size - 1)]
        prefs(context).edit()
            .putInt(KEY_FALLOS, fallos)
            .putLong(KEY_PROXIMO, System.currentTimeMillis() + espera * 1000)
            .apply()
        return espera
    }

    private fun registrarExito(context: Context) {
        prefs(context).edit().putInt(KEY_FALLOS, 0).putLong(KEY_PROXIMO, 0L).apply()
    }

    fun url(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "") ?: ""

    /** @return null si se guardó; si no, el motivo. */
    fun guardarUrl(context: Context, url: String): String? {
        val u = url.trim()
        if (u.isNotEmpty() && !u.startsWith("https://")) return "Solo se permiten direcciones https://"
        if (u.length > 300) return "Dirección demasiado larga"
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_URL, u).apply()
        return null
    }

    fun ultimoResultado(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ULTIMO, "Sin sincronizaciones aún") ?: ""

    private fun guardarResultado(context: Context, texto: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ULTIMO, texto).apply()
    }

    fun hayInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(red) ?: return false
        return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Envía todos los pendientes en lotes. Seguro de llamar seguido: sale rápido si no hay nada.
     * @param forzar true = intento manual o "volvió la red": no espera el reintento programado.
     */
    suspend fun sincronizar(context: Context, forzar: Boolean = false): String {
        if (!candado.tryLock()) return "Ya hay una sincronización en curso"
        enCurso = true
        return try {
            if (!forzar && segundosParaReintento(context) > 0) {
                "Reintento automático programado en ${segundosParaReintento(context)} s"
            } else {
                sincronizarInterno(context)
            }
        } finally {
            enCurso = false
            candado.unlock()
        }
    }

    private suspend fun sincronizarInterno(context: Context): String = withContext(Dispatchers.IO) {
        val bd = DatabaseHelper(context)
        if (bd.contarPendientesSync() == 0) return@withContext "Nada pendiente"
        val destino = url(context)
        if (destino.isEmpty()) {
            return@withContext "Sin destino configurado: los datos quedan guardados en el teléfono"
        }
        // La clave de firma no está en el código: la define el administrador (guardada cifrada)
        val claveFirma = ClavesSeguras.claveHmac(context)
            ?: return@withContext "Falta la clave de firma HMAC: el ADMINISTRADOR debe ingresarla"
        if (!hayInternet(context)) {
            return@withContext "Sin internet: ${bd.contarPendientesSync()} registros en espera"
        }
        var enviados = 0
        while (true) {
            val lote = bd.pendientesSync(LOTE)
            if (lote.isEmpty()) break
            val ok = enviarLote(destino, lote, claveFirma)
            if (!ok) {
                bd.sumarIntentoSync(lote.map { it.id })
                val espera = registrarFallo(context)
                val r = "Falló el envío (sin respuesta 2xx). Enviados: $enviados, pendientes: ${bd.contarPendientesSync()}. " +
                        "Reintento automático en $espera s"
                guardarResultado(context, r)
                return@withContext r
            }
            bd.marcarSincronizados(lote.map { it.id })
            enviados += lote.size
        }
        registrarExito(context)
        val r = "OK: $enviados registros sincronizados"
        guardarResultado(context, r)
        r
    }

    private fun enviarLote(destino: String, lote: List<FilaSync>, claveFirma: ByteArray): Boolean {
        val arreglo = JSONArray()
        for (f in lote) {
            arreglo.put(
                JSONObject()
                    .put("clave", f.clave)
                    .put("fecha", f.fecha)
                    .put("usuario", f.usuario)
                    .put("tipo", f.tipo)
                    .put("detalle", f.detalle)
            )
        }
        val cuerpo = JSONObject()
            .put("dispositivo", "AlarmaPescaIoT")
            .put("version", 3)
            .put("eventos", arreglo)
            .toString()
            .toByteArray(Charsets.UTF_8)

        var conexion: HttpURLConnection? = null
        return try {
            conexion = URL(destino).openConnection() as HttpURLConnection
            conexion.requestMethod = "POST"
            conexion.connectTimeout = 8000
            conexion.readTimeout = 8000
            conexion.doOutput = true
            conexion.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // Integridad: el servidor recalcula el HMAC-SHA256 del cuerpo y lo compara
            conexion.setRequestProperty("X-Firma-HMAC-SHA256", CriptoLocal.firmaServidor(cuerpo, claveFirma))
            conexion.setFixedLengthStreamingMode(cuerpo.size)
            conexion.outputStream.use { it.write(cuerpo) }
            conexion.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            conexion?.disconnect()
        }
    }
}
