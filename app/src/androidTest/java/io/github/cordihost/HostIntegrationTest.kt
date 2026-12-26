package io.github.cordihost

import android.app.Application
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.Access
import io.github.cordihost.host.Backend
import io.github.cordihost.host.HostApplication
import io.github.cordihost.host.Phase
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class HostIntegrationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val host get() = (context.applicationContext as HostApplication).controller

    private fun webView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                webView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun screenshot(name: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle()
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        context.openFileOutput(name, Application.MODE_PRIVATE).use {
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    @Test
    fun missingShizukuStillGivesAnInteractiveAppUidPty() {
        compose.waitUntil(15000) { host.state.value.access == Access.MISSING }
        compose.onNodeWithText("打开终端").assertIsDisplayed()
        screenshot("home.png")
        compose.onNodeWithText("打开终端").performClick()
        compose.waitUntil(20000) { host.state.value.phase in setOf(Phase.ACTIVE, Phase.FAILED) }
        assertEquals(host.state.value.error, Phase.ACTIVE, host.state.value.phase)
        assertEquals(Backend.NATIVE, host.state.value.backend)
        assertEquals("BusyBox", host.state.value.localShell)
        compose.waitUntil(15000) {
            compose.onAllNodesWithContentDescription("终端视图").fetchSemanticsNodes().isNotEmpty()
        }
        val root = compose.activity.window.decorView
        val ready = AtomicReference("false")
        compose.waitUntil(15000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript("Boolean(window.output)", ready::set)
            }
            ready.get() == "true"
        }
        val result = File(context.filesDir, "home/pty-check.txt")
        if (result.exists()) assertTrue(result.delete())
        compose.runOnUiThread {
            // Exercise xterm -> origin-checked message listener -> PTY -> persistent HOME.
            webView(root)!!.evaluateJavascript(
                "term.paste('id -u > pty-check.txt; tty >> pty-check.txt; stty size >> pty-check.txt; echo READY-\\'\\'PTY; uname -m\\r')",
                null
            )
        }
        compose.waitUntil(12000) { result.exists() && result.readLines().size >= 3 }
        val lines = result.readLines()
        assertEquals(Process.myUid().toString(), lines[0])
        assertTrue(lines[1].startsWith("/dev/pts/"))
        assertTrue(lines[2].split(" ").all { it.toInt() > 0 })
        val output = AtomicReference("false")
        compose.waitUntil(12000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "Array.from({length:term.buffer.active.length},(_,i)=>term.buffer.active.getLine(i).translateToString()).join('').includes('READY-PTY')",
                    output::set
                )
            }
            output.get() == "true"
        }
        screenshot("terminal.png")
        compose.onNodeWithContentDescription("返回工作区").performClick()
        compose.onNodeWithText("进入终端").performClick()
        compose.onNodeWithContentDescription("停止会话").performClick()
        compose.onNodeWithText("停止").performClick()
        compose.waitUntil(10000) { host.state.value.phase == Phase.IDLE }
        assertTrue(result.exists())
    }
}
