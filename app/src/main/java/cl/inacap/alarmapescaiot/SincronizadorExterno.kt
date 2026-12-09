package cl.inacap.alarmapescaiot

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sincroniza la cola local (tabla cola_sync) con un almacenamiento externo vía HTTPS (POST JSON).
 *
 * Flujo store-and-forward:
 *   Arduino (cola RAM) --BT--> App (SQLite cola_sync) --HTTPS--> almacenamiento externo
 *
 * - Solo se borra de la cola lo que el servidor confirma con HTTP 2xx.
 * - Solo se aceptan URL https:// (cifrado en tránsito, ISO/IEC 27001 A.8.24).
 * - El usuario viaja seudonimizado (ver SecurityISO27400.seudonimo).
 *
 * Destinos de prueba: Firebase Realtime Database (https://<proyecto>-default-rtdb.firebaseio.com/eventos.json)
 * o https://webhook.site/<id> para ver lo que llega.
 */
object SincronizadorExterno {

    private const val PREFS = "sync_externo"
    private const val KEY_URL = "url"
    private const val KEY_ULTIMO = "ultimo_resultado"
    const val LOTE = 50

    fun url(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_URL, "") ?: ""

    /** @return null si se guardó; si no, el motivo. */
    fun guardarUrl(context: Context, url: String): String? {
        val u = url.trim()
        if (u.isNotEmpty() && !u.startsWith("https://")) return "Solo se permiten direcciones https://"
        if (u.length > 300) return "Dirección demasiado larga"
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_URL, u).apply()
        return null
    }

    fun ultimoResultado(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ULTIMO, "Sin sincronizaciones aún") ?: ""

    private fun guardarResultado(context: Context, texto: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ULTIMO, texto).apply()
    }

    fun hayInternet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val red = cm.activeNetwork ?: return false
        val cap = cm.getNetworkCapabilities(red) ?: return false
        return cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** Envía todos los pendientes en lotes. Seguro de llamar seguido: sale rápido si no hay nada. */
    suspend fun sincronizar(context: Context): String = withContext(Dispatchers.IO) {
        val bd = DatabaseHelper(context)
        if (bd.contarPendientesSync() == 0) return@withContext "Nada pendiente"
        val destino = url(context)
        if (destino.isEmpty()) {
            return@withContext "Sin destino configurado: los datos quedan guardados en el teléfono"
        }
        if (!hayInternet(context)) {
            return@withContext "Sin internet: ${bd.contarPendientesSync()} registros en espera"
        }
        var enviados = 0
        while (true) {
            val lote = bd.pendientesSync(LOTE)
            if (lote.isEmpty()) break
            val ok = enviarLote(destino, lote)
            if (!ok) {
                bd.sumarIntentoSync(lote.map { it.id })
                val r = "Falló el envío; se reintentará. Enviados: $enviados, pendientes: ${bd.contarPendientesSync()}"
                guardarResultado(context, r)
                return@withContext r
            }
            bd.marcarSincronizados(lote.map { it.id })
            enviados += lote.size
        }
        val r = "OK: $enviados registros sincronizados"
        guardarResultado(context, r)
        r
    }

    private fun enviarLote(destino: String, lote: List<FilaSync>): Boolean {
        val arreglo = JSONArray()
        for (f in lote) {
            arreglo.put(
                JSONObject()
                    .put("clave", f.clave)
                    .put("fecha", f.fecha)
                    .put("usuario", f.usuario)
                    .put("tipo", f.tipo)
                    .put("detalle", f.detalle)
            )
        }
        val cuerpo = JSONObject()
            .put("dispositivo", "AlarmaPescaIoT")
            .put("version", 3)
            .put("eventos", arreglo)
            .toString()
            .toByteArray(Charsets.UTF_8)

        var conexion: HttpURLConnection? = null
        return try {
            conexion = URL(destino).openConnection() as HttpURLConnection
            conexion.requestMethod = "POST"
            conexion.connectTimeout = 8000
            conexion.readTimeout = 8000
            conexion.doOutput = true
            conexion.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            // Integridad: el servidor recalcula el HMAC-SHA256 del cuerpo y lo compara
            conexion.setRequestProperty("X-Firma-HMAC-SHA256", CriptoLocal.firmaServidor(cuerpo))
            conexion.setFixedLengthStreamingMode(cuerpo.size)
            conexion.outputStream.use { it.write(cuerpo) }
            conexion.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            conexion?.disconnect()
        }
    }
}
