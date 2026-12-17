package cl.inacap.alarmapescaiot.Screens

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import cl.inacap.alarmapescaiot.EstadoAlarma
import cl.inacap.alarmapescaiot.EstadoConexion
import cl.inacap.alarmapescaiot.SecurityISO27400
import cl.inacap.alarmapescaiot.descripcion
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NodoCanaScreen(
    usuario: String,
    manager: BluetoothIoTManager,
    onVolver: () -> Unit
) {
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }
    val estado = manager.estado

    var inclinado by rememberSaveable { mutableStateOf(false) }
    var vibracion by rememberSaveable { mutableStateOf(0f) }
    var umbral by rememberSaveable { mutableStateOf(60f) }

    // Sensor real: el acelerómetro del teléfono hace de SW-520D (inclinación)
    var usarAcelerometro by rememberSaveable { mutableStateOf(true) }
    var anguloActual by remember { mutableStateOf(0) }
    var calibrar by remember { mutableStateOf(true) }

    var ledRojo by remember { mutableStateOf(false) }
    var testLed by remember { mutableStateOf(false) }
    var buzzer by remember { mutableStateOf(false) }
    var ultimoComando by remember { mutableStateOf("Ninguno") }
    var tramasRechazadas by remember { mutableStateOf(0) }
    var ultimoRechazo by remember { mutableStateOf("-") }

    // Almacenamiento temporal del nodo: piques guardados hasta que la Consola confirme (AEV)
    // Se guarda en el teléfono: no se pierde al cambiar de modo, rotar o cerrar la app
    val inicial = remember { cl.inacap.alarmapescaiot.ColaNodoPersistente.cargar(contexto) }
    val bootId = inicial.bootId
    var colaEventos by remember { mutableStateOf(inicial.cola) }   // (id, instante)
    var siguienteId by remember { mutableStateOf(inicial.siguienteId) }
    LaunchedEffect(colaEventos, siguienteId) {
        cl.inacap.alarmapescaiot.ColaNodoPersistente.guardar(
            contexto, cl.inacap.alarmapescaiot.ColaNodoPersistente.Estado(bootId, colaEventos, siguienteId)
        )
    }

    val pique = inclinado || vibracion >= umbral
    val estadoAlarma: EstadoAlarma = when {
        buzzer -> EstadoAlarma.Activa
        pique -> EstadoAlarma.Silenciada
        else -> EstadoAlarma.Reposo
    }

    LaunchedEffect(pique) {
        if (pique) {
            ledRojo = true
            buzzer = true
            colaEventos = colaEventos + (siguienteId to System.currentTimeMillis())
            siguienteId++
            bd.registrarEvento(
                usuario, "PIQUE",
                "Pique simulado (inclinación=$inclinado, vibración=${vibracion.toInt()}, umbral=${umbral.toInt()})"
            )
        } else {
            ledRojo = false
        }
    }

    DisposableEffect(usarAcelerometro) {
        val sm = contexto.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val acel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var base: FloatArray? = null
        val oyente = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val g = e.values.copyOf(3)
                if (calibrar || base == null) {           // posición de reposo = "caña derecha"
                    base = g
                    calibrar = false
                }
                val b = base ?: return
                val prod = g[0] * b[0] + g[1] * b[1] + g[2] * b[2]
                val n = Math.sqrt((g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).toDouble()) *
                        Math.sqrt((b[0] * b[0] + b[1] * b[1] + b[2] * b[2]).toDouble())
                if (n < 1e-3) return
                val ang = Math.toDegrees(Math.acos((prod / n).coerceIn(-1.0, 1.0))).toInt()
                anguloActual = ang
                // histéresis: se inclina sobre 35°, vuelve a normal bajo 25° (evita parpadeos)
                if (!inclinado && ang > 35) inclinado = true
                else if (inclinado && ang < 25) inclinado = false
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (usarAcelerometro && acel != null) {
            sm.registerListener(oyente, acel, SensorManager.SENSOR_DELAY_UI)
        }
        onDispose { sm.unregisterListener(oyente) }
    }

    LaunchedEffect(buzzer) {
        if (buzzer) {
            // El teléfono suena como el buzzer del Arduino
            val tono = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: RuntimeException) { null }
            tono?.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 3000)
            delay(3000)
            tono?.release()
            buzzer = false
            // Igual que el Arduino: terminado el sonido, el LED se apaga si ya no hay pique
            if (!(inclinado || vibracion >= umbral)) ledRojo = false
        }
    }

    LaunchedEffect(testLed) {
        if (testLed) {
            delay(2000)
            testLed = false
        }
    }

    // Telemetría por CAMBIO + latido cada 2 s (antes: cada 500 ms) => menos radio, menos batería
    LaunchedEffect(estado) {
        if (estado is EstadoConexion.Conectado) {
            var ultimo = ""
            var ultimoEnvio = 0L
            var ultimoEvt = 0L
            while (true) {
                val i = if (inclinado) 1 else 0
                val p = if (inclinado || vibracion >= umbral) 1 else 0
                val l = if (ledRojo || testLed) 1 else 0
                val b = if (buzzer) 1 else 0
                val valor = "$i;${vibracion.toInt()};$p;$l;$b;${umbral.toInt()}"
                val ahora = System.currentTimeMillis()
                if (valor != ultimo || ahora - ultimoEnvio >= 2000) {
                    manager.enviar("SENSOR", valor)
                    ultimo = valor
                    ultimoEnvio = ahora
                }
                val primero = colaEventos.firstOrNull()
                if (primero != null && ahora - ultimoEvt >= 1500) {
                    val edad = (ahora - primero.second) / 1000
                    manager.enviar("EVT", "$bootId;${primero.first};$edad;PIQUE")
                    ultimoEvt = ahora
                }
                delay(250)
            }
        }
    }

    DisposableEffect(Unit) {
        manager.onTrama = { t ->
            if (t.tipo == "CMD") {
                if (SecurityISO27400.comandoValido(t.valor)) {
                    when {
                        t.valor == "ACTIVAR_ALARMA" -> {
                            ledRojo = true
                            buzzer = true
                        }
                        t.valor == "SILENCIAR_ALARMA" -> {
                            buzzer = false
                            ledRojo = false
                        }
                        t.valor == "TEST_LED" -> testLed = true
                        t.valor.startsWith("UMBRAL:") -> umbral = t.valor.removePrefix("UMBRAL:").toFloat()
                    }
                    ultimoComando = t.valor
                    bd.registrarEvento(usuario, "COMANDO", "Ejecutado: ${t.valor} (orden remota)")
                    manager.enviar("ACK", t.valor)
                } else {
                    manager.enviar("NACK", "DESCONOCIDO")
                }
            } else if (t.tipo == "AEV") {
                val c = t.valor.split(";")
                if (c.size == 2 && c[0] == bootId) {
                    val id = c[1].toIntOrNull()
                    colaEventos = colaEventos.filter { it.first != id }
                }
            }
        }
        manager.onRechazo = { motivo ->
            tramasRechazadas++
            ultimoRechazo = motivo
        }
        onDispose {
            manager.onTrama = {}
            manager.onRechazo = {}
        }
    }

    val colorEstado = when (estado) {
        is EstadoConexion.Conectado -> Color(0xFF2E7D32)
        is EstadoConexion.Error -> Color.Red
        else -> Color.Gray
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Nodo Caña IoT") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(16.dp).clip(CircleShape).background(colorEstado))
                Spacer(Modifier.size(8.dp))
                Text(estado.descripcion())
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { manager.iniciarServidor() }) { Text("Iniciar servidor") }
                Button(onClick = { manager.cerrar() }) { Text("Detener") }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("SW-520D Inclinación: ", fontWeight = FontWeight.Bold)
                Text(if (inclinado) "INCLINADA" else "Normal")
                Spacer(Modifier.size(8.dp))
                Switch(
                    checked = inclinado,
                    onCheckedChange = { inclinado = it },
                    enabled = !usarAcelerometro
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Usar inclinación real del teléfono")
                Spacer(Modifier.size(8.dp))
                Switch(checked = usarAcelerometro, onCheckedChange = { usarAcelerometro = it; calibrar = true })
            }
            if (usarAcelerometro) {
                Text("Ángulo: $anguloActual° (se activa sobre 35°)")
                Button(onClick = { calibrar = true }) { Text("Calibrar posición de reposo") }
            }

            Text("SW-420 Vibración: ${vibracion.toInt()}", fontWeight = FontWeight.Bold)
            Slider(
                value = vibracion,
                onValueChange = { vibracion = it },
                valueRange = 0f..100f
            )
            Text("Umbral de vibración: ${umbral.toInt()}")
            Slider(
                value = umbral,
                onValueChange = { umbral = it },
                valueRange = 0f..100f
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(if (ledRojo || testLed) Color.Red else Color.DarkGray)
                    )
                    Text("LED rojo")
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(56.dp)
                            .background(if (buzzer) Color(0xFFFF9800) else Color.DarkGray)
                    )
                    Text(if (buzzer) "BUZZER SONANDO" else "Buzzer apagado")
                }
            }

            Text("Alarma: ${estadoAlarma.descripcion()}", style = MaterialTheme.typography.titleMedium)
            Text("Último comando remoto: $ultimoComando")
            Text("Piques en cola (sin confirmar por la Consola): ${colaEventos.size}")
            Text("Tramas rechazadas (ISO 27400): $tramasRechazadas")
            Text("Último motivo: $ultimoRechazo")

            Button(onClick = onVolver, modifier = Modifier.fillMaxWidth()) { Text("Volver") }
        }
    }
}