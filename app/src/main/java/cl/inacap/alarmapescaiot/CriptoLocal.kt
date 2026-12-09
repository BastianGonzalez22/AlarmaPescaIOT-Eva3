package cl.inacap.alarmapescaiot

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cifrado en reposo y control de integridad (ISO/IEC 27001 A.8.24).
 *
 * - AES-256-GCM con una clave guardada en el Android Keystore: la clave nunca sale del
 *   hardware seguro del teléfono y no se puede copiar. GCM cifra y además detecta cualquier
 *   modificación del dato guardado.
 * - HMAC-SHA256 para firmar los datos que se envían al servidor externo (por HTTPS/TLS).
 */
object CriptoLocal {

    private const val ALIAS = "alarma_pesca_aes256"
    private const val PREFIJO = "aes1:"
    private const val TRANSFORMACION = "AES/GCM/NoPadding"

    // Clave compartida con el servidor para verificar la firma HMAC-SHA256 de la sincronización.
    private val CLAVE_HMAC_SERVIDOR = "AlarmaPescaIoT-HMAC-2026-clave-compartida-32B".toByteArray(Charsets.UTF_8)

    /** Obtiene (o crea la primera vez) la clave AES-256 del Android Keystore. */
    private fun clave(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existente = ks.getKey(ALIAS, null) as? SecretKey
        if (existente != null) return existente
        val generador = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generador.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generador.generateKey()
    }

    /** Cifra un texto con AES-256-GCM. Resultado: "aes1:" + Base64(IV + cifrado + etiqueta). */
    fun cifrar(texto: String): String {
        val cifrador = Cipher.getInstance(TRANSFORMACION)
        cifrador.init(Cipher.ENCRYPT_MODE, clave())
        val iv = cifrador.iv
        val cifrado = cifrador.doFinal(texto.toByteArray(Charsets.UTF_8))
        return PREFIJO + Base64.encodeToString(iv + cifrado, Base64.NO_WRAP)
    }

    fun estaCifrado(valor: String): Boolean = valor.startsWith(PREFIJO)

    /**
     * Descifra un valor guardado. Si el dato fue alterado, GCM lo detecta y devuelve null.
     * Los registros antiguos (anteriores a esta versión, sin cifrar) se devuelven tal cual.
     */
    fun descifrar(valor: String): String? {
        if (!estaCifrado(valor)) return valor
        return try {
            val datos = Base64.decode(valor.removePrefix(PREFIJO), Base64.NO_WRAP)
            val iv = datos.copyOfRange(0, 12)
            val cifrador = Cipher.getInstance(TRANSFORMACION)
            cifrador.init(Cipher.DECRYPT_MODE, clave(), GCMParameterSpec(128, iv))
            String(cifrador.doFinal(datos, 12, datos.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    /** Firma HMAC-SHA256 (en hexadecimal) de los datos enviados al servidor. */
    fun firmaServidor(datos: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(CLAVE_HMAC_SERVIDOR, "HmacSHA256"))
        return mac.doFinal(datos).joinToString("") { "%02x".format(it) }
    }
}
