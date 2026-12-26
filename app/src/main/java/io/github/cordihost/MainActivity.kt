package io.github.cordihost

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import android.graphics.Color
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import io.github.cordihost.host.HostApplication
import io.github.cordihost.host.IncomingShare
import io.github.cordihost.ui.CordiHost

class MainActivity : ComponentActivity() {
    private val controller get() = (application as HostApplication).controller
    private val incoming = mutableStateOf<IncomingShare?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        if (savedInstanceState?.getBoolean("shareConsumed") != true) readShare(intent)
        setContent { CordiHost(controller, incoming.value) { incoming.value = null } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            setIntent(intent)
            readShare(intent)
        }
    }

    private fun readShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        incoming.value = IncomingShare.parse(this, intent)
        if (incoming.value == null) Toast.makeText(this, "无法读取分享内容，请使用文件交换", Toast.LENGTH_SHORT).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("shareConsumed", incoming.value == null)
        super.onSaveInstanceState(outState)
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        val ctrl = KeyEvent.META_CTRL_ON
        val both = ctrl or KeyEvent.META_SHIFT_ON
        data.add(KeyboardShortcutGroup("CordiHost · 终端", listOf(
            KeyboardShortcutInfo("新建终端", KeyEvent.KEYCODE_T, both),
            KeyboardShortcutInfo("下一个终端", KeyEvent.KEYCODE_TAB, ctrl),
            KeyboardShortcutInfo("上一个终端", KeyEvent.KEYCODE_TAB, both)
        )))
        if (controller.state.value.workstation) {
            val desktop = ctrl or KeyEvent.META_ALT_ON
            data.add(KeyboardShortcutGroup("CordiHost · Debian 桌面", listOf(
                KeyboardShortcutInfo("桌面终端", KeyEvent.KEYCODE_T, desktop),
                KeyboardShortcutInfo("文件管理器", KeyEvent.KEYCODE_E, desktop),
                KeyboardShortcutInfo("文本编辑器", KeyEvent.KEYCODE_M, desktop),
                KeyboardShortcutInfo("全部应用", KeyEvent.KEYCODE_A, desktop),
                KeyboardShortcutInfo("任务管理器", KeyEvent.KEYCODE_P, desktop)
            )))
        }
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
