package cl.inacap.alarmapescaiot.Screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.inacap.alarmapescaiot.BluetoothIoTManager
import cl.inacap.alarmapescaiot.DatabaseHelper
import cl.inacap.alarmapescaiot.DispositivoBt
import cl.inacap.alarmapescaiot.EstadoAlarma
import cl.inacap.alarmapescaiot.EstadoConexion
import cl.inacap.alarmapescaiot.SecurityISO27400
import cl.inacap.alarmapescaiot.descripcion
import kotlinx.coroutines.delay

private const val ESPERA_ACK_MS = 1500L
private const val MAX_REINTENTOS_CMD = 3
private const val VIGENCIA_CMD_MS = 60_000L   // un comando en espera por reconexión caduca al minuto

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConsolaPescadorScreen(
    usuario: String,
    esAdmin: Boolean,
    manager: BluetoothIoTManager,
    onHistorial: () -> Unit,
    onVolver: () -> Unit
) {
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }
    val estado = manager.estado
    val conectado = estado is EstadoConexion.Conectado

    var dispositivos by remember { mutableStateOf(listOf<DispositivoBt>()) }

    // Telemetría recibida desde el nodo (Arduino o teléfono-nodo)
    var inclinacion by remember { mutableStateOf(false) }
    var vibracion by remember { mutableStateOf(0) }
    var pique by remember { mutableStateOf(false) }
    var led by remember { mutableStateOf(false) }
    var buzzer by remember { mutableStateOf(false) }
    var umbralNodo by remember { mutableStateOf(-1) }
    var ultimoDatoMs by remember { mutableStateOf(0L) }

    var umbralDeseado by rememberSaveable { mutableStateOf(60f) }
    var ultimoAck by rememberSaveable { mutableStateOf("Sin comandos enviados") }
    var tramasRechazadas by remember { mutableStateOf(0) }
    var ultimoRechazo by remember { mutableStateOf("-") }
    var eventosRecibidos by remember { mutableStateOf(0) }
    var pendientesSync by remember { mutableStateOf(0) }
    var reloj by remember { mutableStateOf(0L) }

    // Medición de consumo de batería mientras la consola está abierta
    val gestorBateria = remember { contexto.getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager }
    fun nivelBateria() = gestorBateria.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
    val bateriaInicial = remember { nivelBateria() }
    val inicioMedicion = remember { System.currentTimeMillis() }

    // Comando en curso (se reintenta hasta recibir ACK)
    var comandoPendiente by remember { mutableStateOf<String?>(null) }
    var comandoDesdeMs by remember { mutableStateOf(0L) }
    var envioN by remember { mutableStateOf(0) }
    var orden by remember { mutableStateOf(0) }

    val perdidaEnlace = estado is EstadoConexion.Reconectando ||
            (estado is EstadoConexion.Error && ultimoDatoMs > 0)

    val estadoAlarma: EstadoAlarma = when {
        buzzer -> EstadoAlarma.Activa
        pique -> EstadoAlarma.Silenciada
        else -> EstadoAlarma.Reposo
    }

    // Permisos Bluetooth: se pueden pedir de nuevo desde esta pantalla
    var problemaBt by remember { mutableStateOf(manager.problemaBluetooth()) }
    var permisosPedidos by remember { mutableStateOf(false) }
    fun refrescarDispositivos() {
        problemaBt = manager.problemaBluetooth()
        dispositivos = manager.dispositivosEmparejados()
    }
    val pedirPermisos = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permisosPedidos = true
        refrescarDispositivos()
    }
    fun abrirAjustesApp() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", contexto.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        contexto.startActivity(intent)
    }

    LaunchedEffect(Unit) {
        if (!SecurityISO27400.tienePermisos(contexto)) {
            pedirPermisos.launch(SecurityISO27400.permisosRequeridos())
        }
        refrescarDispositivos()
        // Resiliencia ante interrupciones: al volver a la Consola (o reabrir la app) se
        // reconecta solo al último nodo usado, sin que el usuario tenga que elegirlo de nuevo.
        val ultimo = manager.ultimoDispositivoGuardado()
        if (ultimo != null && manager.problemaBluetooth() == null &&
            (manager.estado is EstadoConexion.Desconectado || manager.estado is EstadoConexion.Error)
        ) {
            manager.conectarA(ultimo)
        }
    }

    // Al volver de segundo plano (llamada, pantalla bloqueada, otra app) se retoma el enlace
    val ciclo = LocalLifecycleOwner.current
    DisposableEffect(ciclo) {
        val observador = LifecycleEventObserver { _, evento ->
            if (evento == Lifecycle.Event.ON_START) {
                manager.reanudar()
                pendientesSync = bd.contarPendientesSync()
            }
        }
        ciclo.lifecycle.addObserver(observador)
        onDispose { ciclo.lifecycle.removeObserver(observador) }
    }

    // Refresco liviano de la pantalla (1 vez por segundo) y del contador de la cola
    LaunchedEffect(Unit) {
        while (true) {
            reloj = System.currentTimeMillis()
            if (reloj / 1000 % 5 == 0L) pendientesSync = bd.contarPendientesSync()
            delay(1000)
        }
    }

    // Reintento de comandos con confirmación (ACK). Los comandos son idempotentes.
    LaunchedEffect(comandoPendiente, envioN, orden, conectado) {
        val cmd = comandoPendiente ?: return@LaunchedEffect
        // Estado pendiente: si se cae el enlace, el comando espera la reconexión (máx. 60 s)
        if (!conectado) {
            if (System.currentTimeMillis() - comandoDesdeMs > VIGENCIA_CMD_MS) {
                ultimoAck = "Comando $cmd descartado: no se recuperó el enlace en 60 s"
                bd.registrarEvento(usuario, "ENLACE", "Comando $cmd caducado sin enlace")
                comandoPendiente = null
            } else {
                ultimoAck = "Comando $cmd en espera: se enviará al reconectar"
                delay(5_000)
                orden++
            }
            return@LaunchedEffect
        }
        if (envioN > MAX_REINTENTOS_CMD) {
            ultimoAck = "Sin ACK para $cmd tras $MAX_REINTENTOS_CMD intentos (revise el enlace)"
            bd.registrarEvento(usuario, "ENLACE", "Comando $cmd sin confirmación del nodo")
            comandoPendiente = null
            return@LaunchedEffect
        }
        if (!manager.enviar("CMD", cmd)) {
            if (System.currentTimeMillis() - comandoDesdeMs > VIGENCIA_CMD_MS) {
                ultimoAck = "Comando $cmd descartado: sesión segura no disponible en 60 s"
                comandoPendiente = null
            } else {
                ultimoAck = "Comando $cmd en espera: sesión segura no disponible"
                delay(1_000)
                orden++
            }
            return@LaunchedEffect
        }
        ultimoAck = "Esperando ACK de $cmd (intento $envioN)..."
        delay(ESPERA_ACK_MS)
        if (comandoPendiente == cmd) envioN++
    }

    DisposableEffect(Unit) {
        manager.onTrama = { t ->
            when (t.tipo) {
                "SENSOR" -> {
                    val c = t.valor.split(";")
                    if (c.size >= 5) {
                        inclinacion = c[0] == "1"
                        vibracion = c[1].toIntOrNull()?.coerceIn(0, 100) ?: 0
                        pique = c[2] == "1"
                        led = c[3] == "1"
                        buzzer = c[4] == "1"
                        if (c.size >= 6) umbralNodo = c[5].toIntOrNull() ?: -1
                        ultimoDatoMs = System.currentTimeMillis()
                    }
                }
                "EVT" -> {
                    // EVT|BOOT;ID;EDAD_SEG;TIPO  -> se guarda (sin duplicar) y se confirma con AEV
                    val c = t.valor.split(";")
                    val id = c.getOrNull(1)?.toIntOrNull()
                    val edad = c.getOrNull(2)?.toLongOrNull()
                    if (c.size == 4 && c[0].length == 4 && id != null && edad != null && edad in 0..864000) {
                        if (bd.guardarEventoNodo(usuario, c[0], id, edad, c[3])) eventosRecibidos++
                        manager.enviar("AEV", "${c[0]};$id")
                        pendientesSync = bd.contarPendientesSync()
                    }
                }
                "ACK" -> {
                    if (t.valor == comandoPendiente) comandoPendiente = null
                    ultimoAck = "ACK recibido: ${t.valor}"
                    bd.registrarEvento(usuario, "COMANDO", "${t.valor} confirmado por el Nodo (ACK)")
                }
                "NACK" -> {
                    comandoPendiente = null
                    ultimoAck = "NACK (rechazado por el nodo): ${t.valor}"
                }
                else -> { }
            }
        }
        manager.onRechazo = { motivo ->
            tramasRechazadas++
            ultimoRechazo = motivo
        }
        manager.onEnlace = { ok ->
            if (ok) {
                bd.registrarEvento(usuario, "ENLACE", "Sesión segura establecida (cifrado + MAC v3)")
            } else {
                bd.registrarEvento(usuario, "ENLACE", "Pérdida de enlace: reconexión automática en curso")
            }
        }
        onDispose {
            manager.onTrama = {}
            manager.onRechazo = {}
            manager.onEnlace = {}
            // Al cambiar de pantalla o de modo con un comando sin confirmar, queda registrado
            comandoPendiente?.let {
                bd.registrarEvento(usuario, "COMANDO", "$it cancelado al salir de la Consola (sin ACK)")
            }
        }
    }

    fun enviarComando(comando: String) {
        if (!SecurityISO27400.comandoValido(comando)) {
            ultimoAck = "Comando inválido (bloqueado en la app)"
            return
        }
        // Control por roles: el operador solo puede silenciar y probar el LED
        val soloAdmin = comando == "ACTIVAR_ALARMA" || comando.startsWith("UMBRAL:")
        if (soloAdmin && !esAdmin) {
            ultimoAck = "Acción reservada al ADMINISTRADOR"
            return
        }
        comandoPendiente = comando
        comandoDesdeMs = System.currentTimeMillis()
        envioN = 1
        orden++
    }

    val colorEstado = when (estado) {
        is EstadoConexion.Conectado -> Color(0xFF2E7D32)
        is EstadoConexion.Reconectando -> Color(0xFFF9A825)
        is EstadoConexion.Error -> Color.Red
        else -> Color.Gray
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Consola del Pescador") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(16.dp).clip(CircleShape).background(colorEstado))
                Spacer(Modifier.size(8.dp))
                Text(estado.descripcion())
            }

            if (perdidaEnlace) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Red)
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = Color.White)
                    Spacer(Modifier.size(8.dp))
                    Text(
                        "Pérdida de enlace: reconectando solo. El nodo sigue alarmando localmente y guarda los piques.",
                        color = Color.White, fontWeight = FontWeight.Bold
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Color.Gray)
                    .padding(8.dp)
            ) {
                Text("Inclinación (SW-520D): ${if (inclinacion) "INCLINADA" else "Normal"}")
                Text("Vibración (SW-420): $vibracion %   ·   Umbral en el nodo: ${if (umbralNodo >= 0) umbralNodo else "-"}")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(24.dp).clip(CircleShape).background(if (led) Color.Red else Color.DarkGray))
                    Text("LED")
                    Box(Modifier.size(24.dp).background(if (buzzer) Color(0xFFFF9800) else Color.DarkGray))
                    Text("Buzzer")
                }
                Text("Alarma: ${estadoAlarma.descripcion()}", fontWeight = FontWeight.Bold)
                val edad = if (ultimoDatoMs == 0L) "sin datos" else "hace ${((reloj - ultimoDatoMs) / 1000).coerceAtLeast(0)} s"
                Text("Último dato: $edad", style = MaterialTheme.typography.bodySmall)
                val bateriaActual = remember(reloj / 30_000) { nivelBateria() }
                val minutos = ((reloj.coerceAtLeast(inicioMedicion) - inicioMedicion) / 60_000).coerceAtLeast(0)
                Text(
                    "Batería: $bateriaActual% · consumo en esta sesión: ${(bateriaInicial - bateriaActual).coerceAtLeast(0)}% en $minutos min",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = { enviarComando("ACTIVAR_ALARMA") },
                    enabled = conectado && esAdmin,
                    modifier = Modifier.weight(1f)
                ) { Text("Activar") }
                Button(
                    onClick = { enviarComando("SILENCIAR_ALARMA") },
                    enabled = conectado,
                    modifier = Modifier.weight(1f)
                ) { Text("Silenciar") }
                Button(
                    onClick = { enviarComando("TEST_LED") },
                    enabled = conectado,
                    modifier = Modifier.weight(1f)
                ) { Text("Test LED") }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Umbral: ${umbralDeseado.toInt()}", modifier = Modifier.weight(0.35f))
                Slider(
                    value = umbralDeseado,
                    onValueChange = { umbralDeseado = it },
                    enabled = esAdmin,
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(0.4f)
                )
                OutlinedButton(
                    onClick = { enviarComando("UMBRAL:${umbralDeseado.toInt()}") },
                    enabled = conectado && esAdmin,
                    modifier = Modifier.weight(0.35f)
                ) { Text("Enviar") }
            }

            Text(ultimoAck, style = MaterialTheme.typography.titleSmall)
            Text("Tramas rechazadas (ISO 27400): $tramasRechazadas · $ultimoRechazo")
            Text(
                "Eventos del nodo recibidos: $eventosRecibidos · Pendientes por sincronizar: $pendientesSync · Reconexiones: ${manager.reconexiones}",
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Dispositivos emparejados (HC-05 o teléfono-nodo)", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Button(onClick = { refrescarDispositivos() }) {
                    Text("Actualizar")
                }
            }

            val problema = problemaBt
            if (problema != null) {
                Text(problema, color = Color.Red, fontWeight = FontWeight.Bold)
                if (!SecurityISO27400.tienePermisos(contexto)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { pedirPermisos.launch(SecurityISO27400.permisosRequeridos()) }) {
                            Text("Dar permisos")
                        }
                        if (permisosPedidos) {
                            // Si se rechazó dos veces, Android ya no muestra el aviso: hay que ir a Ajustes
                            OutlinedButton(onClick = { abrirAjustesApp() }) { Text("Abrir Ajustes") }
                        }
                    }
                }
            } else if (dispositivos.isEmpty()) {
                Text("No hay equipos emparejados. Empareje el HC-05 en Ajustes > Bluetooth (PIN 1234) y toque Actualizar.")
            }
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(dispositivos) { d ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { manager.conectarA(d.direccion) }
                            .padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.Phone, contentDescription = null)
                        Spacer(Modifier.size(8.dp))
                        Column {
                            Text(d.nombre, fontWeight = FontWeight.Bold)
                            Text(d.direccion)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { manager.cerrar() }, modifier = Modifier.weight(1f)) { Text("Desconectar") }
                Button(onClick = onHistorial, modifier = Modifier.weight(1f)) { Text("Historial") }
                Button(onClick = onVolver, modifier = Modifier.weight(1f)) { Text("Volver") }
            }
        }
    }
}
