package cl.inacap.alarmapescaiot

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.app.ActivityCompat

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (!SecurityISO27400.tienePermisos(this)) {
            ActivityCompat.requestPermissions(this, SecurityISO27400.permisosRequeridos(), 100)
        }
        setContent {
            NavegacionApp()
        }
    }
}