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

            Button(onClick = onCerrarSesion, modifier = Modifier.fillMaxWidth()) {
                Text("Cerrar sesión")
            }
        }
    }
}