package cl.inacap.alarmapescaiot.Screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cl.inacap.alarmapescaiot.DatabaseHelper
import cl.inacap.alarmapescaiot.SecurityISO27400

@Composable
fun LoginScreen(
    onLoginExitoso: (String) -> Unit,
    onRecuperar: () -> Unit
) {
    val contexto = LocalContext.current
    val bd = remember { DatabaseHelper(contexto) }

    var usuario by rememberSaveable { mutableStateOf("") }
    var clave by rememberSaveable { mutableStateOf("") }
    var respuesta by rememberSaveable { mutableStateOf("") }
    var indicePregunta by rememberSaveable { mutableStateOf(0) }
    var modoRegistro by rememberSaveable { mutableStateOf(false) }
    var mantenerSesion by rememberSaveable { mutableStateOf(true) }
    var mensaje by remember { mutableStateOf("") }
    // true cuando la cuenta escrita quedó bloqueada (se muestra el aviso en rojo)
    var cuentaBloqueada by remember { mutableStateOf(false) }

    // Política de contraseñas fuertes (se evalúa mientras el usuario escribe)
    val errorClave = SecurityISO27400.validarFortaleza(clave, usuario)

    // Validación del usuario (solo letras, números y _ : además protege la ruta de navegación)
    fun usuarioValido(): Boolean {
        if (usuario.length < 3 || !usuario.all { it.isLetterOrDigit() || it == '_' }) {
            mensaje = "Usuario: mínimo 3 caracteres (letras, números o _)"
            return false
        }
        return true
    }

    Scaffold { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (modoRegistro) {
                Text("Crear cuenta", style = MaterialTheme.typography.headlineMedium)
            } else {
                Icon(Icons.Default.Lock, contentDescription = "Seguridad", modifier = Modifier.size(64.dp))
                Spacer(modifier = Modifier.size(8.dp))
                Text("Alarma de Pique IoT", style = MaterialTheme.typography.headlineMedium)
            }
            Spacer(modifier = Modifier.size(16.dp))

            TextField(
                value = usuario,
                onValueChange = { usuario = it },
                label = { Text("Usuario") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.size(8.dp))
            TextField(
                value = clave,
                onValueChange = { clave = it },
                label = { Text("Contraseña") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )

            if (modoRegistro) {
                // ---------------- MODO REGISTRO ----------------
                Spacer(modifier = Modifier.size(4.dp))
                Text(
                    "Mínimo 8 caracteres con mayúscula, minúscula, número y símbolo",
                    style = MaterialTheme.typography.bodySmall
                )
                if (clave.isNotEmpty()) {
                    Text(
                        if (errorClave == null) "✔ Contraseña segura" else "✖ $errorClave",
                        color = if (errorClave == null) Color(0xFF2E7D32) else Color.Red,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.size(8.dp))
                Text("Pregunta de seguridad (para recuperar la contraseña):")
                Text(
                    SecurityISO27400.PREGUNTAS_SEGURIDAD[indicePregunta],
                    fontWeight = FontWeight.Bold
                )
                Button(onClick = {
                    indicePregunta = (indicePregunta + 1) % SecurityISO27400.PREGUNTAS_SEGURIDAD.size
                }) { Text("Cambiar pregunta") }
                TextField(
                    value = respuesta,
                    onValueChange = { respuesta = it },
                    label = { Text("Respuesta") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.size(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            if (usuarioValido()) {
                                if (errorClave != null) {
                                    mensaje = "Contraseña débil: $errorClave"
                                } else if (respuesta.trim().length < 3) {
                                    mensaje = "Escriba una respuesta de seguridad (mínimo 3 letras)"
                                } else {
                                    val pregunta = SecurityISO27400.PREGUNTAS_SEGURIDAD[indicePregunta]
                                    val rolAsignado = bd.registrarUsuario(usuario, clave, pregunta, respuesta)
                                    if (rolAsignado != null) {
                                        mensaje = "Cuenta creada con rol $rolAsignado. Ahora puede ingresar."
                                        modoRegistro = false
                                        clave = ""
                                        respuesta = ""
                                    } else {
                                        mensaje = "Ese usuario ya existe"
                                    }
                                }
                            }
                        }
                    ) { Text("Crear cuenta") }

                    Button(onClick = {
                        modoRegistro = false
                        mensaje = ""
                    }) { Text("Volver") }
                }
            } else {
                // ---------------- MODO INGRESO ----------------
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = mantenerSesion, onCheckedChange = { mantenerSesion = it })
                    Text("Mantener sesión iniciada")
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        // Control de acceso: tras 3 intentos fallidos la cuenta queda bloqueada
                        onClick = {
                            cuentaBloqueada = false
                            if (usuarioValido()) {
                                if (bd.estaBloqueado(usuario)) {
                                    cuentaBloqueada = true
                                } else if (bd.validarCredenciales(usuario, clave)) {
                                    bd.reiniciarIntentos(usuario)
                                    if (mantenerSesion) {
                                        SecurityISO27400.guardarSesion(contexto, usuario, bd.obtenerRol(usuario))
                                    } else {
                                        SecurityISO27400.cerrarSesion(contexto)
                                    }
                                    onLoginExitoso(usuario)
                                } else {
                                    val quedan = bd.registrarFalloLogin(usuario)
                                    when {
                                        quedan == 0 -> cuentaBloqueada = true
                                        quedan > 0 -> mensaje = "Credenciales inválidas. Le quedan $quedan intento(s)"
                                        else -> mensaje = "Credenciales inválidas"
                                    }
                                }
                            }
                        }
                    ) { Text("Ingresar") }

                    Button(onClick = {
                        modoRegistro = true
                        mensaje = ""
                    }) { Text("Registrar") }
                }

                Spacer(modifier = Modifier.size(12.dp))
                Text(
                    "¿Olvidó su contraseña?",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { onRecuperar() }
                )
            }

            Spacer(modifier = Modifier.size(12.dp))
            if (cuentaBloqueada && !modoRegistro) {
                Text(
                    "Cuenta bloqueada por ${SecurityISO27400.MAX_INTENTOS} intentos fallidos. " +
                        "Para desbloquearla use \"¿Olvidó su contraseña?\" o pida a un ADMINISTRADOR que la desbloquee.",
                    color = Color.Red,
                    fontWeight = FontWeight.Bold
                )
            } else {
                Text(mensaje)
            }
        }
    }
}
