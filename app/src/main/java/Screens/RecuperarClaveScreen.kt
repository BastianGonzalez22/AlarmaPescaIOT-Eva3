package cl.inacap.alarmapescaiot.Screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cl.inacap.alarmapescaiot.DatabaseHelper
import cl.inacap.alarmapescaiot.SecurityISO27400

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecuperarClaveScreen(onVolver: () -> Unit) {
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }

    var usuario by rememberSaveable { mutableStateOf("") }
    var pregunta by rememberSaveable { mutableStateOf<String?>(null) }
    var respuesta by rememberSaveable { mutableStateOf("") }
    var nuevaClave by rememberSaveable { mutableStateOf("") }
    var mensaje by remember { mutableStateOf("") }
    var exito by remember { mutableStateOf(false) }
    var intentosFallidos by remember { mutableStateOf(0) }

    // La nueva contraseña también debe cumplir la política de contraseñas fuertes
    val errorClave = SecurityISO27400.validarFortaleza(nuevaClave, usuario)
    val preguntaActual = pregunta

    Scaffold(
        topBar = { TopAppBar(title = { Text("Recuperar contraseña") }) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            TextField(
                value = usuario,
                onValueChange = { usuario = it },
                label = { Text("Usuario") },
                singleLine = true,
                enabled = preguntaActual == null && !exito,
                modifier = Modifier.fillMaxWidth()
            )

            if (preguntaActual == null) {
                // Paso 1: buscar la cuenta
                Button(onClick = {
                    val encontrada = bd.obtenerPregunta(usuario)
                    if (encontrada == null) {
                        mensaje = "Usuario no encontrado o cuenta sin pregunta de seguridad"
                    } else {
                        pregunta = encontrada
                        mensaje = ""
                    }
                }) { Text("Buscar cuenta") }
            } else if (!exito) {
                // Paso 2: responder y definir la nueva contraseña
                Text("Pregunta de seguridad:")
                Text(preguntaActual, fontWeight = FontWeight.Bold)
                TextField(
                    value = respuesta,
                    onValueChange = { respuesta = it },
                    label = { Text("Respuesta") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                TextField(
                    value = nuevaClave,
                    onValueChange = { nuevaClave = it },
                    label = { Text("Nueva contraseña") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Mínimo 8 caracteres con mayúscula, minúscula, número y símbolo",
                    style = MaterialTheme.typography.bodySmall
                )
                if (nuevaClave.isNotEmpty()) {
                    Text(
                        if (errorClave == null) "✔ Contraseña segura" else "✖ $errorClave",
                        color = if (errorClave == null) Color(0xFF2E7D32) else Color.Red,
                        fontWeight = FontWeight.Bold
                    )
                }
                Button(
                    // Control de acceso: tras 3 respuestas incorrectas se bloquea
                    enabled = intentosFallidos < 3,
                    onClick = {
                        if (errorClave != null) {
                            mensaje = "Contraseña débil: $errorClave"
                        } else if (bd.restablecerClave(usuario, respuesta, nuevaClave)) {
                            exito = true
                            mensaje = "Contraseña actualizada y cuenta desbloqueada. Ya puede ingresar."
                        } else {
                            intentosFallidos++
                            mensaje = "Respuesta incorrecta (intento $intentosFallidos de 3)"
                        }
                    }
                ) { Text("Restablecer contraseña") }

                if (intentosFallidos >= 3) {
                    Text("Demasiados intentos. Salga y vuelva a abrir esta pantalla.")
                }
            }

            Text(mensaje)
            Button(onClick = onVolver, modifier = Modifier.fillMaxWidth()) {
                Text(if (exito) "Ir al inicio de sesión" else "Volver")
            }
        }
    }
}
