package io.github.cordihost

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.github.cordihost.host.HostApplication
import io.github.cordihost.ui.CordiHost

class MainActivity : ComponentActivity() {
    private val controller get() = (application as HostApplication).controller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent { CordiHost(controller) }
    }

    override fun onResume() {
        super.onResume()
        controller.visible(true)
    }

    override fun onPause() {
        controller.visible(false)
        super.onPause()
    }
}
