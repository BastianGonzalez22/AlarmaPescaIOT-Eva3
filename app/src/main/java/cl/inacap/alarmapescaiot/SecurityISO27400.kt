package cl.inacap.alarmapescaiot

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import java.security.SecureRandom

sealed class ResultadoTrama {
    data class Valida(val secuencia: Int, val tipo: String, val valor: String) : ResultadoTrama()
    data class Invalida(val motivo: String) : ResultadoTrama()
}

object SecurityISO27400 {

    // El armado/validación de tramas (cifrado + MAC + sesión) está en ProtocoloSeguro.kt (v3).
    val TIPOS_VALIDOS = listOf("SENSOR", "PING", "PONG", "CMD", "ACK", "NACK", "EVT", "AEV", "HELLO")
    val COMANDOS_VALIDOS = listOf("ACTIVAR_ALARMA", "SILENCIAR_ALARMA", "TEST_LED")

    /** Lista blanca de comandos (validación de entrada). Acepta además UMBRAL:0..100. */
    fun comandoValido(cmd: String): Boolean {
        if (cmd in COMANDOS_VALIDOS) return true
        if (!cmd.startsWith("UMBRAL:")) return false
        val n = cmd.removePrefix("UMBRAL:")
        return n.length in 1..3 && n.all { it in '0'..'9' } && n.toInt() in 0..100
    }

    fun generarSalt(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return aHex(bytes)
    }

    fun hashSha256(clave: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return aHex(digest.digest((salt + clave).toByteArray(Charsets.UTF_8)))
    }

    private fun aHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private const val PREFS = "sesion_iot"
    private const val KEY_USUARIO = "usuario_activo"      // formato antiguo (texto plano): se elimina
    private const val KEY_SESION = "sesion_cifrada"

    // ---- Roles (control de acceso, ISO/IEC 27001 A.5.15 / A.8.2) ----------------------
    const val ROL_ADMIN = "ADMINISTRADOR"
    const val ROL_OPERADOR = "OPERADOR"

    data class Sesion(val usuario: String, val rol: String)

    /** La sesión guardada vence a las 8 horas: hay que volver a ingresar. */
    const val DURACION_SESION_MS = 8L * 60 * 60 * 1000

    /** Guarda la sesión CIFRADA con AES-256-GCM (usuario, rol y vencimiento). */
    fun guardarSesion(context: Context, usuario: String, rol: String) {
        val vence = System.currentTimeMillis() + DURACION_SESION_MS
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SESION, CriptoLocal.cifrar("$usuario|$rol|$vence"))
            .remove(KEY_USUARIO)
            .apply()
    }

    /** Devuelve la sesión si es válida: cifrada, sin alterar y no vencida. Si no, la borra. */
    fun obtenerSesion(context: Context): Sesion? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val valor = prefs.getString(KEY_SESION, null)
        if (valor == null || !CriptoLocal.estaCifrado(valor)) {
            cerrarSesion(context)
            return null
        }
        val partes = CriptoLocal.descifrar(valor)?.split("|")
        val vence = partes?.getOrNull(2)?.toLongOrNull()
        if (partes == null || partes.size != 3 || vence == null || System.currentTimeMillis() > vence) {
            cerrarSesion(context)
            return null
        }
        return Sesion(partes[0], partes[1])
    }

    fun cerrarSesion(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_USUARIO).remove(KEY_SESION).apply()
    }

    // ---- Bloqueo por intentos fallidos ------------------------------------------------
    const val MAX_INTENTOS = 3


    fun permisosRequeridos(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+ : permisos de ejecución. BLUETOOTH_SCAN se declara "neverForLocation".
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            // Android 7 a 11: permisos normales (se otorgan al instalar).
            // No se pide ubicación: la app solo usa equipos ya emparejados (minimización de datos).
            arrayOf(
                Manifest.permission.BLUETOOTH,
                Manifest.permission.BLUETOOTH_ADMIN
            )
        }

    fun tienePermisos(context: Context): Boolean =
        permisosRequeridos().all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }

    // ---- Política de contraseñas fuertes y recuperación (ISO 27400) ----------------
    val PREGUNTAS_SEGURIDAD = listOf(
        "¿Cómo se llamaba tu primera mascota?",
        "¿En qué ciudad naciste?",
        "¿Cuál es el nombre de tu mejor amigo de la infancia?",
        "¿Cuál fue la marca de tu primera caña de pescar?"
    )

    private val CLAVES_COMUNES = listOf(
        "password", "contrasena", "contraseña", "qwerty", "123456", "abcdef", "admin", "letmein"
    )

    /** @return null si la contraseña es fuerte; si no, el motivo del rechazo. */
    fun validarFortaleza(clave: String, usuario: String): String? {
        if (clave.length < 8) return "Debe tener al menos 8 caracteres"
        if (!clave.any { it.isUpperCase() }) return "Debe incluir una mayúscula"
        if (!clave.any { it.isLowerCase() }) return "Debe incluir una minúscula"
        if (!clave.any { it.isDigit() }) return "Debe incluir un número"
        if (clave.all { it.isLetterOrDigit() }) return "Debe incluir un símbolo (ej: ! @ # % &)"
        if (usuario.length >= 3 && clave.lowercase().contains(usuario.lowercase())) {
            return "No debe contener el nombre de usuario"
        }
        if (CLAVES_COMUNES.any { clave.lowercase().contains(it) }) {
            return "Es una contraseña demasiado común"
        }
        if (clave.windowed(3).any { it[0] == it[1] && it[1] == it[2] }) {
            return "No debe repetir el mismo carácter 3 veces seguidas"
        }
        return null
    }

    // ---- Protección de datos personales (Ley 19.628 / 21.719, ISO/IEC 27701) ---------
    private const val KEY_SAL_INSTALACION = "sal_instalacion"

    /**
     * Seudónimo estable del usuario para enviar al almacenamiento externo:
     * el servidor nunca recibe el nombre de usuario real.
     */
    fun seudonimo(context: Context, usuario: String): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var sal = prefs.getString(KEY_SAL_INSTALACION, null)
        if (sal == null) {
            sal = generarSalt()
            prefs.edit().putString(KEY_SAL_INSTALACION, sal).apply()
        }
        return "u-" + hashSha256(usuario, sal).take(12)
    }

    /** La respuesta de seguridad no distingue mayúsculas ni espacios sobrantes. */
    fun normalizarRespuesta(respuesta: String): String = respuesta.trim().lowercase()
}
