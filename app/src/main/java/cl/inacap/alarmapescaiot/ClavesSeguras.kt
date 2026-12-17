package cl.inacap.alarmapescaiot

import android.content.Context
import java.security.SecureRandom

/**
 * Claves secretas del sistema. NINGUNA está escrita en el código fuente:
 *  - Clave del nodo (128 bits): la genera el Arduino al azar en su primer encendido, la guarda en
 *    su EEPROM y la muestra solo por el cable USB (Monitor Serie). El administrador la ingresa una vez.
 *  - Clave de firma HMAC del servidor: la define el administrador junto con la URL del servidor.
 * Ambas se guardan en el teléfono cifradas con AES-256-GCM (clave en el Android Keystore).
 */
object ClavesSeguras {

    private const val PREFS = "claves_seguras"
    private const val CLAVE_NODO = "clave_nodo"
    private const val CLAVE_HMAC = "clave_hmac"
    const val LARGO_CLAVE_NODO = 32          // 16 bytes en hexadecimal
    const val LARGO_MIN_HMAC = 16

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Deja solo los caracteres hexadecimales (acepta "A1B2-C3D4-..." tal como lo muestra el Arduino). */
    fun normalizar(texto: String): String =
        texto.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

    /** Clave aleatoria (útil para el modo Nodo con un segundo teléfono). */
    fun generarClaveNodo(): String {
        val b = ByteArray(16)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")
    }

    // ------------------------------------------------------------------ clave del nodo
    /** @return mensaje de error, o null si se guardó. */
    fun guardarClaveNodo(context: Context, texto: String): String? {
        val hex = normalizar(texto)
        if (hex.length != LARGO_CLAVE_NODO) {
            return "La clave del nodo debe tener $LARGO_CLAVE_NODO caracteres hexadecimales"
        }
        prefs(context).edit().putString(CLAVE_NODO, CriptoLocal.cifrar(hex)).apply()
        ProtocoloSeguro.configurarClave(hex)
        return null
    }

    /** Carga la clave guardada en el protocolo. @return true si hay una clave válida. */
    fun cargarClaveNodo(context: Context): Boolean {
        val guardada = prefs(context).getString(CLAVE_NODO, null) ?: return false
        val hex = CriptoLocal.descifrar(guardada) ?: return false
        return ProtocoloSeguro.configurarClave(hex)
    }

    fun hayClaveNodo(context: Context): Boolean = prefs(context).contains(CLAVE_NODO)

    // ------------------------------------------------------------------ clave HMAC del servidor
    fun guardarClaveHmac(context: Context, texto: String): String? {
        if (texto.length < LARGO_MIN_HMAC) {
            return "La clave de firma debe tener al menos $LARGO_MIN_HMAC caracteres"
        }
        prefs(context).edit().putString(CLAVE_HMAC, CriptoLocal.cifrar(texto)).apply()
        return null
    }

    fun claveHmac(context: Context): ByteArray? {
        val guardada = prefs(context).getString(CLAVE_HMAC, null) ?: return null
        return CriptoLocal.descifrar(guardada)?.toByteArray(Charsets.UTF_8)
    }

    fun hayClaveHmac(context: Context): Boolean = prefs(context).contains(CLAVE_HMAC)
}
