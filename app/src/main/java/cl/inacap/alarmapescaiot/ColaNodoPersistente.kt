package cl.inacap.alarmapescaiot

import android.content.Context

/**
 * Cola de piques del modo Nodo (teléfono que simula el Arduino) guardada en el teléfono.
 * Antes vivía solo en memoria y se perdía al salir de la pantalla, rotar o cerrar la app;
 * ahora los piques no confirmados por la Consola (AEV) se conservan y se reenvían al volver.
 */
object ColaNodoPersistente {

    private const val PREFS = "cola_nodo"
    private const val BOOT = "boot_id"
    private const val COLA = "cola"
    private const val SIGUIENTE = "siguiente_id"

    data class Estado(val bootId: String, val cola: List<Pair<Int, Long>>, val siguienteId: Int)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun cargar(context: Context): Estado {
        val p = prefs(context)
        val cola = (p.getString(COLA, "") ?: "")
            .split(",")
            .mapNotNull { item ->
                val partes = item.split(":")
                val id = partes.getOrNull(0)?.toIntOrNull()
                val instante = partes.getOrNull(1)?.toLongOrNull()
                if (id != null && instante != null) id to instante else null
            }
        val bootGuardado = p.getString(BOOT, null)
        // Con piques pendientes se conserva el mismo identificador de arranque para que la
        // Consola no los duplique; si la cola está vacía se inicia una "sesión de nodo" nueva.
        return if (cola.isNotEmpty() && bootGuardado != null) {
            Estado(bootGuardado, cola, p.getInt(SIGUIENTE, cola.maxOf { it.first } + 1))
        } else {
            Estado(String.format("%04X", (1..0xFFFF).random()), emptyList(), 1)
        }
    }

    fun guardar(context: Context, estado: Estado) {
        prefs(context).edit()
            .putString(BOOT, estado.bootId)
            .putString(COLA, estado.cola.joinToString(",") { "${it.first}:${it.second}" })
            .putInt(SIGUIENTE, estado.siguienteId)
            .apply()
    }

    fun pendientes(context: Context): Int = cargar(context).cola.size
}
