package cl.inacap.alarmapescaiot.Screens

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.inacap.alarmapescaiot.BluetoothIoTManager
import cl.inacap.alarmapescaiot.SecurityISO27400
import cl.inacap.alarmapescaiot.DatabaseHelper
import cl.inacap.alarmapescaiot.ClavesSeguras
import androidx.compose.material3.OutlinedTextField

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SelectorRolScreen(
    usuario: String,
    rol: String,
    manager: BluetoothIoTManager,
    onNodo: () -> Unit,
    onConsola: () -> Unit,
    onCerrarSesion: () -> Unit
) {
    LaunchedEffect(Unit) { manager.cerrar() }
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }
    var bloqueados by remember { mutableStateOf(bd.usuariosBloqueados()) }
    var hayClave by remember { mutableStateOf(ClavesSeguras.hayClaveNodo(contexto)) }
    var claveTexto by remember { mutableStateOf("") }
    var mensajeClave by remember { mutableStateOf("") }
    // Lo pendiente se conserva al alternar entre modos: se muestra para que el usuario lo sepa
    val pendientesSync = remember { bd.contarPendientesSync() }
    val pendientesNodo = remember { cl.inacap.alarmapescaiot.ColaNodoPersistente.pendientes(contexto) }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Seleccione el rol del equipo") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val esAdmin = rol == SecurityISO27400.ROL_ADMIN
            Text("Bienvenido, $usuario", style = MaterialTheme.typography.titleLarge)
            Text("Rol: $rol", fontWeight = FontWeight.Bold)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, if (esAdmin) Color(0xFFB71C1C) else Color.LightGray)
                    // Solo el administrador puede usar el teléfono como nodo
                    .clickable(enabled = esAdmin) { onNodo() }
                    .padding(20.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(40.dp))
                    Spacer(modifier = Modifier.size(12.dp))
                    Column {
                        Text("MODO NODO CAÑA IoT", fontWeight = FontWeight.Bold)
                        Text("Plan de contingencia: este teléfono simula el Arduino (SW-520D, SW-420, LED y buzzer).")
                        if (!esAdmin) Text("Solo disponible para ADMINISTRADOR", color = Color.Gray)
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, Color(0xFF0D47A1))
                    .clickable { onConsola() }
                    .padding(20.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Notifications, contentDescription = null, modifier = Modifier.size(40.dp))
                    Spacer(modifier = Modifier.size(12.dp))
                    Column {
                        Text("MODO CONSOLA DEL PESCADOR", fontWeight = FontWeight.Bold)
                        Text("Cliente Bluetooth. Se conecta al HC-05 del Arduino (o al teléfono en modo Nodo), monitorea y controla la alarma.")
                    }
                }
            }

            // Solo el administrador puede desbloquear cuentas bloqueadas por intentos fallidos
            if (esAdmin) {
                Text("Cuentas bloqueadas", fontWeight = FontWeight.Bold)
                if (bloqueados.isEmpty()) {
                    Text("No hay cuentas bloqueadas", color = Color.Gray)
                }
                bloqueados.forEach { cuenta ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(cuenta, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            bd.desbloquear(cuenta, usuario)
                            bloqueados = bd.usuariosBloqueados()
                        }) { Text("Desbloquear") }
                    }
                }
            }

            if (pendientesSync > 0 || pendientesNodo > 0) {
                Text(
                    "Pendientes conservados: $pendientesSync registro(s) por sincronizar · " +
                        "$pendientesNodo pique(s) del modo Nodo sin confirmar",
                    color = Color(0xFFE65100)
                )
            }

            // Clave del nodo: no está en el código; el Arduino la muestra por USB y el administrador la ingresa
            Text(
                if (hayClave) "Clave del nodo: configurada (guardada cifrada)" else "Clave del nodo: NO configurada",
                fontWeight = FontWeight.Bold,
                color = if (hayClave) Color(0xFF2E7D32) else Color(0xFFC62828)
            )
            if (esAdmin) {
                OutlinedTextField(
                    value = claveTexto,
                    onValueChange = { claveTexto = it },
                    label = { Text("Clave del nodo (Monitor Serie del Arduino)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val error = ClavesSeguras.guardarClaveNodo(contexto, claveTexto)
                        if (error == null) {
                            hayClave = true
                            claveTexto = ""
                            mensajeClave = "Clave guardada"
                            bd.registrarEvento(usuario, "SEGURIDAD", "Administrador configuró la clave del nodo")
                        } else mensajeClave = error
                    }) { Text("Guardar clave") }
                    OutlinedButton(onClick = {
                        claveTexto = ClavesSeguras.generarClaveNodo()
                        mensajeClave = "Clave aleatoria para modo Nodo: ingrese la misma en ambos teléfonos"
                    }) { Text("Generar") }
                }
                if (mensajeClave.isNotEmpty()) Text(mensajeClave)
            } else if (!hayClave) {
                Text("Pida al ADMINISTRADOR que configure la clave del nodo", color = Color.Gray)
            }

            Button(onClick = onCerrarSesion, modifier = Modifier.fillMaxWidth()) {
                Text("Cerrar sesión")
            }
        }
    }
}