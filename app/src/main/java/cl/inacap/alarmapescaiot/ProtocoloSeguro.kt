package cl.inacap.alarmapescaiot

import java.security.MessageDigest
import java.security.SecureRandom


object ProtocoloSeguro {
    const val VERSION = "v3"
    const val DIR_APP = 'A'
    const val DIR_NODO = 'N'
    const val MAX_PLANO = 48
    const val MAX_TRAMA = 150

    // Claves de sesión: NO están en el código. Se derivan de la clave maestra del nodo
    // (generada por el Arduino y guardada cifrada en el teléfono) con configurarClave().
    @Volatile private var K_ENC: ByteArray? = null
    @Volatile private var K_MAC: ByteArray? = null

    val claveConfigurada: Boolean get() = K_ENC != null && K_MAC != null

    private fun kEnc() = K_ENC ?: throw IllegalStateException("Clave del nodo no configurada")
    private fun kMac() = K_MAC ?: throw IllegalStateException("Clave del nodo no configurada")

    /** Deriva K_ENC y K_MAC desde la clave maestra (32 hex). Igual que ps_configurarClave() del Arduino. */
    fun configurarClave(hex32: String): Boolean {
        if (hex32.length != 32 || !esHex(hex32)) return false
        val maestra = ByteArray(16) { hex32.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun derivar(etiqueta: String): ByteArray {
            val out = ByteArray(16)
            for (j in 0..1) {
                val h = sipHash24(maestra, (etiqueta + j).toByteArray(Charsets.US_ASCII))
                for (i in 0 until 8) out[j * 8 + i] = (h ushr (8 * i)).toByte()
            }
            return out
        }
        K_ENC = derivar("ENC")
        K_MAC = derivar("MAC")
        return true
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // ------------------------------------------------------------------ SipHash-2-4
    private fun le64(b: ByteArray, off: Int): Long {
        var r = 0L
        for (i in 7 downTo 0) r = (r shl 8) or (b[off + i].toLong() and 0xFF)
        return r
    }

    private fun rotl(x: Long, b: Int): Long = java.lang.Long.rotateLeft(x, b)

    private fun sipRound(v: LongArray) {
        v[0] += v[1]; v[1] = rotl(v[1], 13); v[1] = v[1] xor v[0]; v[0] = rotl(v[0], 32)
        v[2] += v[3]; v[3] = rotl(v[3], 16); v[3] = v[3] xor v[2]
        v[0] += v[3]; v[3] = rotl(v[3], 21); v[3] = v[3] xor v[0]
        v[2] += v[1]; v[1] = rotl(v[1], 17); v[1] = v[1] xor v[2]; v[2] = rotl(v[2], 32)
    }

    fun sipHash24(key: ByteArray, m: ByteArray): Long {
        val k0 = le64(key, 0)
        val k1 = le64(key, 8)
        val v = longArrayOf(
            0x736f6d6570736575L xor k0,
            0x646f72616e646f6dL xor k1,
            0x6c7967656e657261L xor k0,
            0x7465646279746573L xor k1
        )
        val bloques = m.size / 8
        for (b in 0 until bloques) {
            val mi = le64(m, 8 * b)
            v[3] = v[3] xor mi; sipRound(v); sipRound(v); v[0] = v[0] xor mi
        }
        var ult = m.size.toLong() shl 56
        for (i in 0 until (m.size and 7)) {
            ult = ult or ((m[8 * bloques + i].toLong() and 0xFF) shl (8 * i))
        }
        v[3] = v[3] xor ult; sipRound(v); sipRound(v); v[0] = v[0] xor ult
        v[2] = v[2] xor 0xffL
        sipRound(v); sipRound(v); sipRound(v); sipRound(v)
        return v[0] xor v[1] xor v[2] xor v[3]
    }

    // --------------------------------------------------------------- cifrado CTR
    private fun ctr(datos: ByteArray, sid: Long, seq: Long, dir: Char) {
        val nonce = ByteArray(10)
        nonce[0] = (sid ushr 24).toByte(); nonce[1] = (sid ushr 16).toByte()
        nonce[2] = (sid ushr 8).toByte(); nonce[3] = sid.toByte()
        nonce[4] = (seq ushr 24).toByte(); nonce[5] = (seq ushr 16).toByte()
        nonce[6] = (seq ushr 8).toByte(); nonce[7] = seq.toByte()
        nonce[8] = dir.code.toByte()
        var ks = 0L
        for (i in datos.indices) {
            if ((i and 7) == 0) {
                nonce[9] = (i / 8).toByte()
                ks = sipHash24(kEnc(), nonce)
            }
            datos[i] = (datos[i].toInt() xor (ks ushr (8 * (i and 7))).toInt()).toByte()
        }
    }

    private fun aHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02X", x.toInt() and 0xFF))
        return sb.toString()
    }

    private fun mac(cabecera: String, dir: Char): String =
        String.format("%016X", sipHash24(kMac(), (cabecera + dir).toByteArray(Charsets.US_ASCII)))

    // -------------------------------------------------------------- construcción
    fun construir(sid: Long, seq: Long, dir: Char, plano: String): String {
        val datos = plano.toByteArray(Charsets.US_ASCII)
        require(datos.isNotEmpty() && datos.size <= MAX_PLANO) { "Mensaje demasiado largo" }
        ctr(datos, sid, seq, dir)
        val cabecera = VERSION + "|" + String.format("%08X", sid and 0xFFFFFFFFL) + "|" +
                seq.toString() + "|" + aHex(datos)
        return cabecera + "|" + mac(cabecera, dir)
    }

    // ------------------------------------------------------------------ apertura
    sealed class Apertura {
        data class Ok(val sid: Long, val seq: Long, val tipo: String, val valor: String) : Apertura()
        data class Error(val motivo: String) : Apertura()
    }

    private fun esHex(s: String) = s.isNotEmpty() && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** Verifica MAC y descifra. La sesión y la secuencia las valida [SesionSegura]. */
    fun abrir(linea: String, dirEsperada: Char): Apertura {
        val l = linea.trimEnd('\r', '\n', ' ')
        if (l.length < 33 || l.length > MAX_TRAMA) return Apertura.Error("Largo de trama inválido")
        val p = l.split("|")
        if (p.size != 5 || p[0] != VERSION) return Apertura.Error("Formato incorrecto")
        if (p[1].length != 8 || !esHex(p[1])) return Apertura.Error("SID inválido")
        if (p[2].isEmpty() || p[2].length > 10 || !p[2].all { it in '0'..'9' }) {
            return Apertura.Error("Secuencia no numérica")
        }
        if (p[3].length % 2 != 0 || p[3].length / 2 > MAX_PLANO || !esHex(p[3])) {
            return Apertura.Error("Carga cifrada inválida")
        }
        if (p[4].length != 16 || !esHex(p[4])) return Apertura.Error("MAC con formato inválido")

        val cabecera = l.substring(0, l.lastIndexOf('|'))
        val esperado = mac(cabecera, dirEsperada).toByteArray(Charsets.US_ASCII)
        val recibido = p[4].uppercase().toByteArray(Charsets.US_ASCII)
        if (!MessageDigest.isEqual(esperado, recibido)) {
            return Apertura.Error("MAC inválido: trama alterada o clave distinta")
        }

        val sid = p[1].toLong(16)
        val seq = p[2].toLong()
        val datos = ByteArray(p[3].length / 2) { i -> p[3].substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        ctr(datos, sid, seq, dirEsperada)
        if (datos.any { it < 32 || it > 126 }) return Apertura.Error("Contenido no imprimible")
        val plano = String(datos, Charsets.US_ASCII)
        val sep = plano.indexOf('|')
        if (sep <= 0) return Apertura.Error("Mensaje sin tipo")
        return Apertura.Ok(sid, seq, plano.substring(0, sep), plano.substring(sep + 1))
    }

    private val azar = SecureRandom()

    /** Número aleatorio de 32 bits distinto de cero (SID / nonce). */
    fun aleatorio32(): Long {
        var r: Long
        do { r = azar.nextInt().toLong() and 0xFFFFFFFFL } while (r == 0L)
        return r
    }
}

/** Resultado de procesar una línea recibida dentro de una sesión. */
sealed class Recepcion {
    data class Datos(val trama: ResultadoTrama.Valida) : Recepcion()
    data class Rechazo(val motivo: String) : Recepcion()
    /** (Rol nodo) llegó un HELLO válido: hay que responder con [respuesta]. */
    data class HelloRecibido(val respuesta: String) : Recepcion()
    /** (Rol consola) el nodo respondió el HELLO: la sesión quedó establecida. */
    object SesionEstablecida : Recepcion()
}

/**
 * Estado de una sesión segura (SID + contadores de secuencia) para un extremo del enlace.
 * La Consola usa DIR_APP (inicia con HELLO); el Nodo simulado usa DIR_NODO (responde).
 */
class SesionSegura(private val miDir: Char) {
    private val dirRemota = if (miDir == ProtocoloSeguro.DIR_APP) ProtocoloSeguro.DIR_NODO else ProtocoloSeguro.DIR_APP

    @Volatile var sid = 0L
        private set
    private var txSeq = 0L
    private var ultimoRx = 0L
    private var nonceHello: String? = null

    val establecida: Boolean get() = sid != 0L

    @Synchronized
    fun reiniciar() {
        sid = 0L; txSeq = 0L; ultimoRx = 0L; nonceHello = null
    }

    /** (Consola) Genera el HELLO que abre una sesión nueva. */
    @Synchronized
    fun iniciarHello(): String {
        reiniciar()
        val nonce = String.format("%08X", ProtocoloSeguro.aleatorio32())
        nonceHello = nonce
        txSeq = 1
        return ProtocoloSeguro.construir(0L, txSeq, miDir, "HELLO|$nonce")
    }

    /** Cifra y firma un mensaje dentro de la sesión. Devuelve null si aún no hay sesión. */
    @Synchronized
    fun sellar(tipo: String, valor: String): String? {
        if (sid == 0L) return null
        txSeq++
        return ProtocoloSeguro.construir(sid, txSeq, miDir, "$tipo|$valor")
    }

    @Synchronized
    fun recibir(linea: String): Recepcion {
        val a = when (val r = ProtocoloSeguro.abrir(linea, dirRemota)) {
            is ProtocoloSeguro.Apertura.Error -> return Recepcion.Rechazo(r.motivo)
            is ProtocoloSeguro.Apertura.Ok -> r
        }
        if (a.tipo == "HELLO") {
            val nonceValido = a.valor.length == 8 && a.valor.all { it in '0'..'9' || it in 'A'..'F' }
            if (!nonceValido) return Recepcion.Rechazo("HELLO con nonce inválido")
            return if (miDir == ProtocoloSeguro.DIR_NODO) {
                if (a.sid != 0L) return Recepcion.Rechazo("HELLO con SID no nulo")
                sid = ProtocoloSeguro.aleatorio32()
                txSeq = 0L
                ultimoRx = a.seq
                txSeq++
                Recepcion.HelloRecibido(ProtocoloSeguro.construir(sid, txSeq, miDir, "HELLO|${a.valor}"))
            } else {
                if (nonceHello == null || a.valor != nonceHello || a.sid == 0L) {
                    return Recepcion.Rechazo("HELLO no solicitado (posible replay)")
                }
                sid = a.sid
                ultimoRx = a.seq
                nonceHello = null
                Recepcion.SesionEstablecida
            }
        }
        if (sid == 0L) return Recepcion.Rechazo("Sin sesión: esperando HELLO")
        if (a.sid != sid) return Recepcion.Rechazo("Sesión distinta (posible replay)")
        if (a.seq <= ultimoRx) return Recepcion.Rechazo("Secuencia repetida (posible replay)")
        if (a.tipo !in SecurityISO27400.TIPOS_VALIDOS) return Recepcion.Rechazo("Tipo de trama desconocido")
        ultimoRx = a.seq
        return Recepcion.Datos(ResultadoTrama.Valida(a.seq.toInt(), a.tipo, a.valor))
    }
}
