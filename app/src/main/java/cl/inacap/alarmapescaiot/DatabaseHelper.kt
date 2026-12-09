package cl.inacap.alarmapescaiot

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Fila pendiente de enviar al almacenamiento externo. */
data class FilaSync(
    val id: Long,
    val clave: String,
    val fecha: String,
    val usuario: String,
    val tipo: String,
    val detalle: String
)

data class Evento(
    val id: Int,
    val fecha: String,
    val usuario: String,
    val tipo: String,
    val detalle: String
)

class DatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, "alarma_pesca.db", null, 5) {

    private val appContext = context.applicationContext

    companion object {
        /** Capacidad del almacenamiento temporal (cola de sincronización). */
        const val CAPACIDAD_COLA_SYNC = 2000
        /** Máximo de eventos que se conservan en el historial local (minimización). */
        const val MAX_EVENTOS_LOCALES = 1000
    }


    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE usuarios (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "usuario TEXT UNIQUE NOT NULL, " +
                    "salt TEXT NOT NULL, " +
                    "hash TEXT NOT NULL, " +
                    "pregunta TEXT, " +
                    "resp_salt TEXT, " +
                    "resp_hash TEXT, " +
                    "rol TEXT NOT NULL DEFAULT 'OPERADOR', " +
                    "intentos INTEGER NOT NULL DEFAULT 0, " +
                    "bloqueado INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE eventos (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "fecha TEXT NOT NULL, " +
                    "usuario TEXT NOT NULL, " +
                    "tipo TEXT NOT NULL, " +
                    "detalle TEXT NOT NULL)"
        )
        crearColaSync(db)
    }

    // Almacenamiento temporal: eventos que aún no llegan al almacenamiento externo.
    private fun crearColaSync(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS cola_sync (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "clave TEXT UNIQUE NOT NULL, " +       // evita duplicados (reintentos del nodo)
                    "fecha TEXT NOT NULL, " +
                    "usuario TEXT NOT NULL, " +            // seudónimo, nunca el usuario real
                    "tipo TEXT NOT NULL, " +
                    "detalle TEXT NOT NULL, " +
                    "intentos INTEGER NOT NULL DEFAULT 0)"
        )
    }

    // v1 -> v2: se agregan las columnas de recuperación sin borrar los usuarios existentes
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE usuarios ADD COLUMN pregunta TEXT")
            db.execSQL("ALTER TABLE usuarios ADD COLUMN resp_salt TEXT")
            db.execSQL("ALTER TABLE usuarios ADD COLUMN resp_hash TEXT")
        }
        // v2 -> v3 (Eva 3): cola de sincronización con almacenamiento externo
        if (oldVersion < 3) crearColaSync(db)
        // v3 -> v4 (Eva 3, corrección): roles. La primera cuenta creada queda como administrador.
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE usuarios ADD COLUMN rol TEXT NOT NULL DEFAULT 'OPERADOR'")
            db.execSQL("UPDATE usuarios SET rol = 'ADMINISTRADOR' WHERE id = (SELECT MIN(id) FROM usuarios)")
        }
        // v4 -> v5: bloqueo permanente de la cuenta tras 3 intentos fallidos
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE usuarios ADD COLUMN intentos INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE usuarios ADD COLUMN bloqueado INTEGER NOT NULL DEFAULT 0")
        }
    }

    // ---- Autenticación ----------------------------------------------------------

    /** Rol del usuario (si no existe, el de menor privilegio). */
    fun obtenerRol(usuario: String): String {
        val cursor = readableDatabase.rawQuery("SELECT rol FROM usuarios WHERE usuario = ?", arrayOf(usuario))
        return cursor.use { c -> if (c.moveToFirst()) c.getString(0) else SecurityISO27400.ROL_OPERADOR }
    }

    private fun hayUsuarios(): Boolean {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM usuarios", null)
        return cursor.use { c -> c.moveToFirst() && c.getInt(0) > 0 }
    }

    /**
     * @return el rol asignado, o null si el usuario ya existe.
     * La primera cuenta del equipo es ADMINISTRADOR; las siguientes, OPERADOR (mínimo privilegio).
     */
    fun registrarUsuario(
        usuario: String,
        clave: String,
        pregunta: String,
        respuesta: String
    ): String? {
        val rol = if (hayUsuarios()) SecurityISO27400.ROL_OPERADOR else SecurityISO27400.ROL_ADMIN
        val salt = SecurityISO27400.generarSalt()
        val respSalt = SecurityISO27400.generarSalt()
        val valores = ContentValues()
        valores.put("usuario", usuario)
        valores.put("salt", salt)
        valores.put("hash", SecurityISO27400.hashSha256(clave, salt))
        valores.put("pregunta", pregunta)
        valores.put("resp_salt", respSalt)
        valores.put(
            "resp_hash",
            SecurityISO27400.hashSha256(SecurityISO27400.normalizarRespuesta(respuesta), respSalt)
        )
        valores.put("rol", rol)
        return if (writableDatabase.insert("usuarios", null, valores) != -1L) rol else null
    }

    fun validarCredenciales(usuario: String, clave: String): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT salt, hash FROM usuarios WHERE usuario = ?",
            arrayOf(usuario)
        )
        val valido = cursor.use { c ->
            if (!c.moveToFirst()) {
                false
            } else {
                val salt = c.getString(0)
                val hashGuardado = c.getString(1)
                val calculado = SecurityISO27400.hashSha256(clave, salt)
                MessageDigest.isEqual(calculado.toByteArray(), hashGuardado.toByteArray())
            }
        }
        return valido
    }

    // ---- Bloqueo de cuentas ---------------------------------------------------------
    // Tras 3 intentos fallidos la cuenta queda bloqueada de forma permanente.
    // Solo se desbloquea recuperando la contraseña o si un ADMINISTRADOR la desbloquea.

    fun estaBloqueado(usuario: String): Boolean {
        val cursor = readableDatabase.rawQuery("SELECT bloqueado FROM usuarios WHERE usuario = ?", arrayOf(usuario))
        return cursor.use { c -> c.moveToFirst() && c.getInt(0) == 1 }
    }

    /** @return intentos que le quedan (0 = recién bloqueada) o -1 si el usuario no existe. */
    fun registrarFalloLogin(usuario: String): Int {
        val cursor = readableDatabase.rawQuery("SELECT intentos FROM usuarios WHERE usuario = ?", arrayOf(usuario))
        val previos = cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
        if (previos < 0) return -1
        val intentos = previos + 1
        val valores = ContentValues()
        valores.put("intentos", intentos)
        if (intentos >= SecurityISO27400.MAX_INTENTOS) valores.put("bloqueado", 1)
        writableDatabase.update("usuarios", valores, "usuario = ?", arrayOf(usuario))
        if (intentos >= SecurityISO27400.MAX_INTENTOS) {
            registrarEvento(usuario, "SEGURIDAD", "Cuenta bloqueada por ${SecurityISO27400.MAX_INTENTOS} intentos fallidos")
            return 0
        }
        return SecurityISO27400.MAX_INTENTOS - intentos
    }

    fun reiniciarIntentos(usuario: String) {
        val valores = ContentValues()
        valores.put("intentos", 0)
        writableDatabase.update("usuarios", valores, "usuario = ?", arrayOf(usuario))
    }

    /** Desbloqueo hecho por un administrador. */
    fun desbloquear(usuario: String, admin: String) {
        val valores = ContentValues()
        valores.put("intentos", 0)
        valores.put("bloqueado", 0)
        writableDatabase.update("usuarios", valores, "usuario = ?", arrayOf(usuario))
        registrarEvento(admin, "SEGURIDAD", "Administrador desbloqueó la cuenta $usuario")
    }

    fun usuariosBloqueados(): List<String> {
        val lista = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT usuario FROM usuarios WHERE bloqueado = 1 ORDER BY usuario", null)
            .use { c -> while (c.moveToNext()) lista.add(c.getString(0)) }
        return lista
    }

    // ---- Recuperación de contraseña (offline, con pregunta de seguridad) -------------

    /** @return la pregunta del usuario, o null si no existe o es una cuenta antigua sin pregunta. */
    fun obtenerPregunta(usuario: String): String? {
        val cursor = readableDatabase.rawQuery(
            "SELECT pregunta FROM usuarios WHERE usuario = ?",
            arrayOf(usuario)
        )
        return cursor.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }

    /** Cambia la contraseña solo si la respuesta de seguridad es correcta. */
    fun restablecerClave(usuario: String, respuesta: String, nuevaClave: String): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT resp_salt, resp_hash FROM usuarios WHERE usuario = ?",
            arrayOf(usuario)
        )
        val respuestaOk = cursor.use { c ->
            if (!c.moveToFirst() || c.isNull(0) || c.isNull(1)) {
                false
            } else {
                val calculado = SecurityISO27400.hashSha256(
                    SecurityISO27400.normalizarRespuesta(respuesta), c.getString(0)
                )
                MessageDigest.isEqual(calculado.toByteArray(), c.getString(1).toByteArray())
            }
        }
        if (!respuestaOk) return false

        val salt = SecurityISO27400.generarSalt()
        val valores = ContentValues()
        valores.put("salt", salt)
        valores.put("hash", SecurityISO27400.hashSha256(nuevaClave, salt))
        // Recuperar la contraseña también desbloquea la cuenta
        valores.put("intentos", 0)
        valores.put("bloqueado", 0)
        val filas = writableDatabase.update("usuarios", valores, "usuario = ?", arrayOf(usuario))
        if (filas > 0) {
            registrarEvento(usuario, "SEGURIDAD", "Contraseña restablecida con pregunta de seguridad")
        }
        return filas > 0
    }

    // ---- Historial ----------------------------------------------------------------

    private fun ahora(desfaseMs: Long = 0): String =
        SimpleDateFormat("dd-MM-yyyy HH:mm:ss", Locale.getDefault())
            .format(Date(System.currentTimeMillis() - desfaseMs))

    /**
     * Guarda un evento en el historial local y, salvo los de SEGURIDAD (que no salen del
     * teléfono), lo deja en la cola para el almacenamiento externo.
     */
    fun registrarEvento(usuario: String, tipo: String, detalle: String, desfaseMs: Long = 0) {
        val fecha = ahora(desfaseMs)
        val valores = ContentValues()
        valores.put("fecha", fecha)
        valores.put("usuario", usuario)
        valores.put("tipo", tipo)
        valores.put("detalle", CriptoLocal.cifrar(detalle))   // cifrado en reposo (AES-256-GCM)
        val id = writableDatabase.insert("eventos", null, valores)
        if (tipo != "SEGURIDAD") {
            encolarSync("APP-" + id + "-" + System.currentTimeMillis(), fecha, usuario, tipo, detalle)
        }
        purgar()
    }

    /**
     * Evento informado por el nodo (EVT). Usa la clave BOOT-ID para no duplicar
     * si el nodo lo reenvía porque no alcanzó a recibir nuestro ACK.
     * @return true si es nuevo.
     */
    fun guardarEventoNodo(usuario: String, boot: String, idEvento: Int, edadSeg: Long, tipo: String): Boolean {
        val clave = "NODO-$boot-$idEvento"
        val fecha = ahora(edadSeg * 1000)
        val detalle = if (tipo == "PIQUE") {
            if (edadSeg > 5) "Pique detectado por el nodo hace $edadSeg s (guardado en el Arduino sin conexión y entregado al reconectar)"
            else "Pique detectado por el nodo"
        } else {
            "Nodo reiniciado o encendido (batería / energía)"
        }
        val nuevo = encolarSync(clave, fecha, usuario, if (tipo == "PIQUE") "PIQUE" else "NODO", detalle)
        if (nuevo) {
            val valores = ContentValues()
            valores.put("fecha", fecha)
            valores.put("usuario", usuario)
            valores.put("tipo", if (tipo == "PIQUE") "PIQUE" else "NODO")
            valores.put("detalle", CriptoLocal.cifrar(detalle))   // cifrado en reposo (AES-256-GCM)
            writableDatabase.insert("eventos", null, valores)
            purgar()
        }
        return nuevo
    }

    private fun encolarSync(clave: String, fecha: String, usuario: String, tipo: String, detalle: String): Boolean {
        val valores = ContentValues()
        valores.put("clave", clave)
        valores.put("fecha", fecha)
        valores.put("usuario", SecurityISO27400.seudonimo(appContext, usuario))
        valores.put("tipo", tipo)
        valores.put("detalle", CriptoLocal.cifrar(detalle))   // cifrado en reposo (AES-256-GCM)
        return writableDatabase.insertWithOnConflict(
            "cola_sync", null, valores, SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    /** Retención limitada: historial y cola no crecen sin control. */
    private fun purgar() {
        writableDatabase.execSQL(
            "DELETE FROM eventos WHERE id NOT IN (SELECT id FROM eventos ORDER BY id DESC LIMIT $MAX_EVENTOS_LOCALES)"
        )
        writableDatabase.execSQL(
            "DELETE FROM cola_sync WHERE id NOT IN (SELECT id FROM cola_sync ORDER BY id DESC LIMIT $CAPACIDAD_COLA_SYNC)"
        )
    }

    // ---- Cola de sincronización -----------------------------------------------------

    fun pendientesSync(limite: Int = 50): List<FilaSync> {
        val lista = mutableListOf<FilaSync>()
        val cursor = readableDatabase.rawQuery(
            "SELECT id, clave, fecha, usuario, tipo, detalle FROM cola_sync ORDER BY id ASC LIMIT $limite",
            null
        )
        cursor.use { c ->
            while (c.moveToNext()) {
                lista.add(FilaSync(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                    CriptoLocal.descifrar(c.getString(5)) ?: "[dato alterado: no se pudo descifrar]"))
            }
        }
        return lista
    }

    fun contarPendientesSync(): Int {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM cola_sync", null)
        return cursor.use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Se borran de la cola SOLO después de que el servidor confirmó (HTTP 2xx). */
    fun marcarSincronizados(ids: List<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) db.delete("cola_sync", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun sumarIntentoSync(ids: List<Long>) {
        for (id in ids) {
            writableDatabase.execSQL("UPDATE cola_sync SET intentos = intentos + 1 WHERE id = ?", arrayOf<Any>(id))
        }
    }

    /** Eventos descifrados. Con [usuario] se devuelven solo los de ese usuario (rol operador). */
    fun obtenerEventos(usuario: String? = null): List<Evento> {
        val lista = mutableListOf<Evento>()
        val cursor = if (usuario == null) {
            readableDatabase.rawQuery(
                "SELECT id, fecha, usuario, tipo, detalle FROM eventos ORDER BY id DESC LIMIT 200", null
            )
        } else {
            readableDatabase.rawQuery(
                "SELECT id, fecha, usuario, tipo, detalle FROM eventos WHERE usuario = ? ORDER BY id DESC LIMIT 200",
                arrayOf(usuario)
            )
        }
        cursor.use { c ->
            while (c.moveToNext()) {
                val detalle = CriptoLocal.descifrar(c.getString(4)) ?: "[dato alterado: no se pudo descifrar]"
                lista.add(Evento(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), detalle))
            }
        }
        return lista
    }
}
