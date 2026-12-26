package io.github.cordihost

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.avf.IVirtualMachineHost
import io.github.cordihost.avf.VmAccess
import io.github.cordihost.host.*
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Only the VM control binder is substituted. The ARM guest and UI are real.
 *  Does not assert platform AVF or Shizuku compatibility. */
class GuestConsoleTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext
    private val application get() = context.applicationContext as DeviceTestApplication
    private lateinit var machine: QemuAccess

    @get:Rule(order = 0) val installGuest: ExternalResource = object : ExternalResource() {
        override fun before() = test.runOnMainSync {
            application.guest = HostController(context, machine = "aarch64") { _, update, _ ->
                QemuAccess(update).also { machine = it }
            }
        }

        override fun after() = test.runOnMainSync { application.guest = null }
    }
    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun failedVmStartOnlyFallsBackInAutoMode() {
        val host = checkNotNull(application.guest)
        machine.reject = true
        try {
            compose.runOnUiThread { host.preference(Preference.AVF) }
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF }
            compose.onNodeWithText("启动虚拟机").performClick()
            compose.waitUntil(15000) { host.state.value.phase == Phase.FAILED }
            assertEquals("模拟设备拒绝创建虚拟机", host.state.value.error)
            assertEquals(Backend.AVF, host.state.value.backend)
            compose.onNodeWithText("自动").performClick()
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF }
            compose.onNodeWithText("启动虚拟机").performClick()
            compose.waitUntil(20000) { host.state.value.phase == Phase.ACTIVE }
            assertEquals(Backend.NATIVE, host.state.value.backend)
            assertEquals("模拟设备拒绝创建虚拟机", host.state.value.fallback)
            assertOutput(host, "id -u", android.os.Process.myUid().toString())
        } finally {
            compose.runOnUiThread { host.stop() }
            compose.waitUntil(15000) { !host.state.value.busy }
            compose.runOnUiThread { host.preference(Preference.AUTO) }
        }
    }

    @Test
    fun androidDrivesDebianOverTheGuestConsole() {
        val host = checkNotNull(application.guest)
        try {
            compose.runOnUiThread {
                host.preference(Preference.AVF)
                host.https(true)
            }
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF }
            compose.onNodeWithText("启动虚拟机").performClick()
            compose.waitUntil(260000) { host.state.value.phase in listOf(Phase.FAILED, Phase.ACTIVE) }
            val state = host.state.value
            assertEquals("${state.error} ${state.diagnostic}", Phase.ACTIVE, state.phase)
            compose.waitUntil(20000) { host.state.value.online }
            compose.waitUntil(15000) {
                compose.onAllNodesWithContentDescription("图形桌面").fetchSemanticsNodes().isNotEmpty()
            }
            assertOutput(host, "printf 'client %s %s\\n' \"$(id -un)\" \"$(uname -m)\"", "client cordi aarch64")
            assertOutput(host, "curl -fsSI --max-time 35 https://deb.debian.org/debian/ >/dev/null && echo TLS-''PASS", "TLS-PASS")
            assertOutput(host, "echo persisted > ~/cordihost-test && echo DISK-''OK", "DISK-OK")
            val rendered = AtomicReference("false")
            val root = compose.activity.window.decorView
            compose.waitUntil(20000) {
                compose.runOnUiThread {
                    webView(root)?.evaluateJavascript(
                        "root.clientHeight > 100 && document.body.innerText.includes('DISK-OK')",
                        rendered::set
                    )
                }
                rendered.get() == "true"
            }
            screenshot("linux.png")
            compose.onNodeWithContentDescription("图形桌面").performClick()
            compose.waitUntil(60000) { host.desktop.value != null || host.state.value.desktopError != null }
            assertNotNull(host.state.value.desktopError, host.desktop.value)
            assertOutput(host, "until test -e /tmp/cordi-xterm-ready; do sleep 1; done; echo XTERM-''READY", "XTERM-READY")
            compose.onNodeWithContentDescription("Linux 桌面").performTouchInput { click(center) }
            assertOutput(host,
                "python3 -c 'from Xlib import display; p=display.Display().screen().root.query_pointer(); print(\"xy\", round(p.root_x/10), round(p.root_y/10))'",
                "xy 51 32")
            screenshot("android-desktop.png")
            compose.onNodeWithContentDescription("返回终端").performClick()
            compose.onNodeWithContentDescription("停止会话").performClick()
            compose.onNodeWithText("停止").performClick()
            compose.waitUntil(50000) { host.state.value.phase == Phase.IDLE }
        } finally {
            compose.runOnUiThread {
                host.stop()
                host.https(false)
                host.preference(Preference.AUTO)
            }
        }
    }

    private fun assertOutput(host: HostController, command: String, expected: String) {
        compose.runOnUiThread { host.keys("$command\r") }
        val end = SystemClock.elapsedRealtime() + 55000
        var text = ""
        var cursor = 0L
        while (SystemClock.elapsedRealtime() < end) {
            host.terminal.after(cursor)?.let {
                cursor = it.first
                text += String(it.second)
            }
            if (text.contains(expected)) return
            SystemClock.sleep(150)
        }
        fail("No $expected in ${text.takeLast(800)}")
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        SystemClock.sleep(800)
        val bitmap = test.uiAutomation.takeScreenshot()
        context.openFileOutput(name, Context.MODE_PRIVATE).use {
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    /** The reverse port exists only in the disposable CI emulator. */
    private class QemuAccess(val update: (Access) -> Unit) : VmAccess, IVirtualMachineHost.Stub() {
        @Volatile var reject = false
        private var socket: Socket? = null
        override fun listen() = Unit
        override fun foreground(value: Boolean) { if (value) refresh() }
        override fun refresh() = update(Access.GRANTED)
        override fun request() = refresh()
        override suspend fun service(): IVirtualMachineHost = this
        override fun probe() = "0\nOnly non-protected VMs are supported."
        override fun hasDisk(instance: String) = false
        override fun deleteDisk(instance: String) = error("Not a persistent VM")
        override fun stop() = close()
        override fun destroy() = close()
        override fun close() { socket?.close() }

        override fun start(instance: String, memoryMiB: Int, console: ParcelFileDescriptor) {
            check(!reject) { "模拟设备拒绝创建虚拟机" }
            val link = Socket("127.0.0.1", 14765)
            socket = link
            val fromApp = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(console.fileDescriptor))
            val toApp = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(console.fileDescriptor))
            thread(isDaemon = true) {
                runCatching { fromApp.use { it.copyTo(link.getOutputStream()) } }
                link.close()
            }
            thread(isDaemon = true) {
                runCatching { toApp.use { link.getInputStream().copyTo(it) } }
                runCatching { android.system.Os.shutdown(fromApp.fd, android.system.OsConstants.SHUT_RDWR) }
                link.close()
            }
        }
    }
}
