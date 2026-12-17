package cl.inacap.alarmapescaiot.Screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cl.inacap.alarmapescaiot.DatabaseHelper
import cl.inacap.alarmapescaiot.SincronizadorExterno
import cl.inacap.alarmapescaiot.ClavesSeguras
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistorialScreen(usuario: String, esAdmin: Boolean, onVolver: () -> Unit) {
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }

    var soloPiques by rememberSaveable { mutableStateOf(false) }
    var recarga by remember { mutableStateOf(0) }

    // El administrador ve todo el historial; el operador solo sus propios eventos
    val eventos = remember(recarga) { bd.obtenerEventos(if (esAdmin) null else usuario) }
    val visibles = if (soloPiques) eventos.filter { it.tipo == "PIQUE" } else eventos
    val totalPiques = eventos.filter { it.tipo == "PIQUE" }.size

    // ---- Almacenamiento externo
    val alcance = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf(SincronizadorExterno.url(contexto)) }
    var resultadoSync by remember { mutableStateOf(SincronizadorExterno.ultimoResultado(contexto)) }
    var claveFirma by remember { mutableStateOf("") }
    // Estado de lo pendiente (se refresca solo): cantidad, fallos seguidos y próximo reintento
    var resumenSync by remember { mutableStateOf(SincronizadorExterno.resumenPendientes(contexto)) }
    LaunchedEffect(Unit) {
        while (true) {
            resumenSync = SincronizadorExterno.resumenPendientes(contexto)
            kotlinx.coroutines.delay(2_000)
        }
    }
    var hayClaveFirma by remember { mutableStateOf(ClavesSeguras.hayClaveHmac(contexto)) }
    val pendientes = remember(recarga) { bd.contarPendientesSync() }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Historial de eventos") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = soloPiques, onCheckedChange = { soloPiques = it })
                Spacer(Modifier.size(8.dp))
                Text("Solo piques")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("${visibles.size} registros · $totalPiques piques en total")
                Button(onClick = { recarga++ }) { Text("Actualizar") }
            }

            // Solo el administrador configura y fuerza la sincronización externa
            if (esAdmin) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFE8F5E9))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Sincronización con almacenamiento externo", fontWeight = FontWeight.Bold)
                    Text("Pendientes en el teléfono: $pendientes")
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("URL https del servidor") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    // Clave de firma HMAC: la define el administrador, no está en el código
                    OutlinedTextField(
                        value = claveFirma,
                        onValueChange = { claveFirma = it },
                        label = { Text(if (hayClaveFirma) "Clave de firma HMAC (configurada)" else "Clave de firma HMAC (mín. 16)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val errorUrl = SincronizadorExterno.guardarUrl(contexto, url)
                            var r = errorUrl ?: "Destino guardado"
                            if (errorUrl == null && claveFirma.isNotEmpty()) {
                                val errorClave = ClavesSeguras.guardarClaveHmac(contexto, claveFirma)
                                if (errorClave == null) {
                                    hayClaveFirma = true
                                    claveFirma = ""
                                    r = "Destino y clave de firma guardados (cifrados)"
                                } else r = errorClave
                            }
                            resultadoSync = r
                        }) { Text("Guardar") }
                        Button(onClick = {
                            resultadoSync = "Sincronizando..."
                            alcance.launch {
                                resultadoSync = SincronizadorExterno.sincronizar(contexto.applicationContext, forzar = true)
                                recarga++
                            }
                        }) { Text("Sincronizar ahora") }
                    }
                    Text(resultadoSync)
                    Text(resumenSync, fontWeight = FontWeight.Bold)
                }
            } else {
                Text("Sincronización automática activa (configuración solo para ADMINISTRADOR)")
                Text(resumenSync, fontWeight = FontWeight.Bold)
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(visibles) { e ->
                    val fondo = when (e.tipo) {
                        "PIQUE" -> Color(0xFFFFCDD2)
                        "COMANDO" -> Color(0xFFBBDEFB)
                        "NODO" -> Color(0xFFE1BEE7)
                        else -> Color(0xFFFFE0B2)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(fondo)
                            .padding(8.dp)
                    ) {
                        Text("${e.fecha} · ${e.tipo}", fontWeight = FontWeight.Bold)
                        Text(e.detalle)
                        Text("Usuario: ${e.usuario}")
                    }
                }
            }

            Button(onClick = onVolver, modifier = Modifier.fillMaxWidth()) { Text("Volver") }
        }
    }
}