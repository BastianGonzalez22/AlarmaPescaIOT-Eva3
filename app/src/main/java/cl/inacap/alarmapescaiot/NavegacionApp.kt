package cl.inacap.alarmapescaiot

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import cl.inacap.alarmapescaiot.Screens.ConsolaPescadorScreen
import cl.inacap.alarmapescaiot.Screens.HistorialScreen
import cl.inacap.alarmapescaiot.Screens.LoginScreen
import cl.inacap.alarmapescaiot.Screens.NodoCanaScreen
import cl.inacap.alarmapescaiot.Screens.RecuperarClaveScreen
import cl.inacap.alarmapescaiot.Screens.SelectorRolScreen

@Composable
fun NavegacionApp() {
    val navController = rememberNavController()
    val contexto = LocalContext.current

    val manager = remember { BluetoothIoTManager.obtener(contexto) }
    // Carga la clave del nodo guardada (cifrada) para el protocolo Bluetooth
    remember { ClavesSeguras.cargarClaveNodo(contexto.applicationContext) }

    // ---- Sincronización con almacenamiento externo (store-and-forward) -------------------
    // 1) cada 60 s mientras la app está abierta (sale de inmediato si no hay pendientes)
    // 2) apenas Android avisa que volvió la red (NetworkCallback)
    var redRecuperada by remember { mutableStateOf(0) }
    DisposableEffect(Unit) {
        val cm = contexto.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                android.os.Handler(android.os.Looper.getMainLooper()).post { redRecuperada++ }
            }
        }
        val registrado = try {
            cm.registerDefaultNetworkCallback(callback); true
        } catch (e: Exception) {
            false
        }
        onDispose { if (registrado) cm.unregisterNetworkCallback(callback) }
    }
    LaunchedEffect(redRecuperada) {
        // Al volver la red se intenta de inmediato, sin esperar el próximo reintento programado
        SincronizadorExterno.sincronizar(contexto.applicationContext, forzar = redRecuperada > 0)
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            // Respeta la espera creciente tras fallos (30 s, 1, 2, 5 y 15 min)
            SincronizadorExterno.sincronizar(contexto.applicationContext)
        }
    }

    val inicio = remember {
        // La sesión guardada va cifrada (AES-256-GCM) y vence a las 8 horas
        val sesion = SecurityISO27400.obtenerSesion(contexto)
        if (sesion != null) "selector/${sesion.usuario}" else "login"
    }

    // Control de acceso por roles: el rol se lee siempre desde la base de datos
    val bd = remember { DatabaseHelper(contexto) }
    fun esAdmin(usuario: String) = bd.obtenerRol(usuario) == SecurityISO27400.ROL_ADMIN

    NavHost(navController = navController, startDestination = inicio) {
        composable("login") {
            LoginScreen(
                onLoginExitoso = { usuario ->
                    navController.navigate("selector/$usuario") {
                        popUpTo("login") { inclusive = true }
                    }
                },
                onRecuperar = { navController.navigate("recuperar") }
            )
        }

        composable("recuperar") {
            RecuperarClaveScreen(onVolver = { navController.popBackStack() })
        }

        composable("selector/{usuario}") { entrada ->
            val usuario = entrada.arguments?.getString("usuario") ?: ""
            SelectorRolScreen(
                usuario = usuario,
                rol = bd.obtenerRol(usuario),
                manager = manager,
                onNodo = { navController.navigate("nodo/$usuario") },
                onConsola = { navController.navigate("consola/$usuario") },
                onCerrarSesion = {
                    SecurityISO27400.cerrarSesion(contexto)
                    navController.navigate("login") {
                        popUpTo(navController.graph.id) { inclusive = true }
                    }
                }
            )
        }

        composable("nodo/{usuario}") { entrada ->
            val usuario = entrada.arguments?.getString("usuario") ?: ""
            if (esAdmin(usuario)) {
                NodoCanaScreen(
                    usuario = usuario,
                    manager = manager,
                    onVolver = { navController.popBackStack() }
                )
            } else {
                // Un operador no puede abrir el modo Nodo aunque llegue a esta ruta
                LaunchedEffect(Unit) { navController.popBackStack() }
            }
        }

        composable("consola/{usuario}") { entrada ->
            val usuario = entrada.arguments?.getString("usuario") ?: ""
            ConsolaPescadorScreen(
                usuario = usuario,
                esAdmin = esAdmin(usuario),
                manager = manager,
                onHistorial = { navController.navigate("historial/$usuario") },
                onVolver = { navController.popBackStack() }
            )
        }

        composable("historial/{usuario}") { entrada ->
            val usuario = entrada.arguments?.getString("usuario") ?: ""
            HistorialScreen(
                usuario = usuario,
                esAdmin = esAdmin(usuario),
                onVolver = { navController.popBackStack() }
            )
        }
    }
}