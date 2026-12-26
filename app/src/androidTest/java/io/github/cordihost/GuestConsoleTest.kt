package io.github.cordihost

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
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
            repeat(2) {
                compose.waitUntil(15000) { host.state.value.selection == Backend.AVF && !machine.bound }
                compose.runOnUiThread {
                    host.start()
                    host.stop()
                }
                compose.waitUntil(15000) { host.state.value.phase == Phase.IDLE }
            }
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF && !machine.bound }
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
            assertFalse(machine.bound)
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
                host.networkMode(NetworkMode.INTERNET)
            }
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF }
            compose.onNodeWithText("启动虚拟机").performClick()
            compose.waitUntil(260000) { host.state.value.phase in listOf(Phase.FAILED, Phase.ACTIVE) }
            val state = host.state.value
            assertEquals("${state.error} ${state.diagnostic}", Phase.ACTIVE, state.phase)
            assertTrue(machine.bound)
            compose.waitUntil(20000) { host.state.value.online }
            assertTrue(host.state.value.publicNetwork)
            compose.waitUntil(15000) {
                compose.onAllNodesWithContentDescription("图形桌面").fetchSemanticsNodes().isNotEmpty()
            }
            assertOutput(host, "printf 'client %s %s\\n' \"$(id -un)\" \"$(uname -m)\"", "client cordi aarch64")
            assertOutput(host, "getent ahostsv4 deb.debian.org >/dev/null && echo DNS-''PASS", "DNS-PASS")
            assertOutput(host, "curl --noproxy '*' -4 -fsSI --max-time 42 https://deb.debian.org/debian/ >/dev/null && echo TLS-''PASS", "TLS-PASS")
            assertOutput(host, "curl -x http://127.0.0.1:3128 -fsSI --max-time 40 https://deb.debian.org/debian/ >/dev/null && echo PROXY-''PASS", "PROXY-PASS")
            assertOutput(host, "echo persisted > ~/cordihost-test && echo DISK-''OK", "DISK-OK")
            verifyPreview(host)
            verifyAndroidAgent(host)
            roundTrip(checkNotNull(host.activeFiles))
            assertOutput(host, "test \"$(stat -c %s 'Share/测试项目 01.bin')\" = 327681 && echo SHARE-''OK", "SHARE-OK")
            compose.runOnUiThread { host.keys("clear\r") }
            assertOutput(host, "uname -srm", "Linux ")
            assertOutput(host, "git --version", "git version ")
            assertOutput(host, "python3 --version", "Python 3.")
            assertOutput(host, "ls -1 Share/", "测试项目 01.bin")
            val rendered = AtomicReference("false")
            val root = compose.activity.window.decorView
            compose.waitUntil(20000) {
                compose.runOnUiThread {
                    webView(root)?.evaluateJavascript(
                        "root.clientHeight > 100 && document.body.innerText.includes('Python 3.') && " +
                            "document.body.innerText.includes('测试项目 01.bin')",
                        rendered::set
                    )
                }
                rendered.get() == "true"
            }
            captureRenderedScreen("linux.png")
            compose.onNodeWithContentDescription("图形桌面").performClick()
            compose.runOnUiThread {
                compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            compose.waitUntil(15000) { context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            compose.waitUntil(60000) { host.desktop.value != null || host.state.value.desktopError != null }
            assertNotNull(host.state.value.desktopError, host.desktop.value)
            assertOutput(host, "until test -e /tmp/cordi-xterm-ready; do sleep 1; done; echo XTERM-''READY", "XTERM-READY")
            waitForDesktop(host)
            compose.onNodeWithContentDescription("Linux 桌面").performTouchInput { click(center) }
            assertOutput(host,
                "python3 -c 'from Xlib import display; p=display.Display().screen().root.query_pointer(); print(\"xy\", round(p.root_x/10), round(p.root_y/10))'",
                "xy 51 32")
            compose.onNodeWithContentDescription("桌面输入").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("uname -srm | tee /tmp/desktop-input")
            compose.onNodeWithText("↵").performClick()
            compose.onNodeWithContentDescription("桌面输入").performClick()
            assertOutput(host,
                "for i in {1..25}; do test -s /tmp/desktop-input && break; sleep 1; done; " +
                    "test \"$(cat /tmp/desktop-input)\" = \"$(uname -srm)\" && echo INPUT-''OK",
                "INPUT-OK")
            waitForDesktop(host, afterInput = true)
            compose.waitForIdle()
            val desktop = compose.onNodeWithContentDescription("Linux 桌面").fetchSemanticsNode().boundsInWindow
            captureRenderedScreen("android-desktop.png") { screen -> hasCommandOutput(screen, desktop) }
            compose.runOnUiThread {
                compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            compose.waitUntil(15000) { context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
            compose.onNodeWithContentDescription("返回终端").performClick()
            compose.onNodeWithContentDescription("停止会话").performClick()
            compose.onNodeWithText("停止").performClick()
            compose.waitUntil(50000) { host.state.value.phase == Phase.IDLE && !machine.bound }
        } finally {
            compose.runOnUiThread {
                host.stop()
                host.networkMode(NetworkMode.OFFLINE)
                host.preference(Preference.AUTO)
            }
        }
    }

    private fun verifyPreview(host: HostController) {
        compose.runOnUiThread {
            host.keys("python3 -m http.server 8765 --bind 127.0.0.1 >/tmp/preview.log 2>&1 &\r")
        }
        assertOutput(host, "curl --retry 12 --retry-connrefused --retry-delay 1 -fsS http://127.0.0.1:8765/cordihost-test | grep -q persisted && echo HTTP-''READY", "HTTP-READY")
        compose.runOnUiThread { host.addPreview(18765, 8765) }
        compose.waitUntil(10000) { host.state.value.previews.isNotEmpty() }
        compose.onNodeWithContentDescription("Agent 与目录").performClick()
        compose.onNodeWithText("添加映射").performScrollTo()
        compose.onNodeWithText("http://127.0.0.1:18765/").assertIsDisplayed()
        captureRenderedScreen("preview.png")
        for (i in 1..2) {
            val response = Socket("127.0.0.1", 18765).use { socket ->
                socket.soTimeout = 20000
                socket.getOutputStream().write("GET /cordihost-test HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readText()
            }
            assertTrue(response, response.contains("200 OK") && response.trimEnd().endsWith("persisted"))
        }
        compose.onNodeWithContentDescription("关闭映射 18765").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        assertTrue(host.state.value.previews.isEmpty())
        assertTrue(runCatching { Socket("127.0.0.1", 18765).close() }.isFailure)
    }

    private fun verifyAndroidAgent(host: HostController) {
        assertOutput(host, "cordi dirs >/dev/null 2>&1 || echo DENIED-''PASS", "DENIED-PASS")
        compose.onNodeWithContentDescription("Agent 与目录").performClick()
        compose.onNodeWithContentDescription("允许本次会话访问 Android 工具").performClick()
        assertTrue(host.state.value.bridgeEnabled)
        compose.onNodeWithContentDescription("返回").performClick()
        assertOutput(host, "cordi status | grep -q AVF && echo ANDROID-''STATUS", "ANDROID-STATUS")
        assertOutput(host, """echo '{"jsonrpc":"2.0","id":7,"method":"tools/list"}' | cordi mcp | grep -q android_pull && echo MCP-''OK""", "MCP-OK")
        compose.runOnUiThread { host.keys("cordi send 'CordiHost approval test' || touch /tmp/denied\r") }
        compose.waitUntil(15000) { host.agent.activity.value?.prompt != null }
        compose.onNodeWithText("CordiHost approval test").assertIsDisplayed()
        captureRenderedScreen("consent.png")
        compose.onNodeWithText("拒绝").performClick()
        assertOutput(host, "test -f /tmp/denied && echo CONSENT-''OK", "CONSENT-OK")
        compose.runOnUiThread { host.enableBridge(false) }
    }

    // The 1024 x 640 XTerm fixture has a banner at y=120 and a prompt at y=170.
    // Both are already visible before input. Look for the next lines in the
    // guest bitmap and independently in the letterboxed Android screenshot.
    private fun hasCommandOutput(bitmap: Bitmap, bounds: Rect): Boolean {
        val scale = minOf(bounds.width / 1024f, bounds.height / 640f)
        val left = (bounds.center.x - 422f * scale).toInt()
        val top = (bounds.center.y - 132f * scale).toInt()
        val width = (800 * scale).toInt()
        val height = (88 * scale).toInt()
        if (left < 0 || top < 0 || width < 1 || height < 1 ||
            left + width > bitmap.width || top + height > bitmap.height) return false
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, left, top, width, height)
        return pixels.count { Color.green(it) > 150 } > pixels.size / 100
    }

    private fun waitForDesktop(host: HostController, afterInput: Boolean = false) {
        val deadline = SystemClock.elapsedRealtime() + 60000
        val region = IntArray(800 * 160)
        var previous: Bitmap? = null
        var ready = false
        while (SystemClock.elapsedRealtime() < deadline) {
            // A real-time sleep alone does not execute delay() in a LaunchedEffect
            // under the Compose test dispatcher. Let the UI request new frames.
            compose.mainClock.advanceTimeBy(210)
            SystemClock.sleep(180)
            val frame = host.desktop.value ?: continue
            if (frame === previous) continue
            previous = frame
            ready = if (afterInput) {
                hasCommandOutput(frame, Rect(0f, 0f, frame.width.toFloat(), frame.height.toFloat()))
            } else {
                frame.getPixels(region, 0, 800, 90, 95, 800, 160)
                region.count { Color.green(it) > 150 } > 250
            }
            if (ready) break
        }
        previous?.let { image ->
            context.openFileOutput("linux-decoded.png", Context.MODE_PRIVATE).use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        assertTrue("No text in the decoded Android desktop", ready)
    }

    private fun assertOutput(host: HostController, command: String, expected: String) {
        var cursor = 0L
        while (true) cursor = host.terminal.after(cursor)?.first ?: break
        compose.runOnUiThread { host.keys("$command\r") }
        val end = SystemClock.elapsedRealtime() + 55000
        var text = ""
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

    /** The reverse port exists only in the disposable CI emulator. */
    private class QemuAccess(val update: (Access) -> Unit) : VmAccess, IVirtualMachineHost.Stub() {
        @Volatile var reject = false
        @Volatile var bound = false
        private var socket: Socket? = null
        override fun listen() = Unit
        override fun foreground(value: Boolean) { if (value) refresh() }
        override fun refresh() = update(Access.GRANTED)
        override fun request() = refresh()
        override suspend fun service(): IVirtualMachineHost {
            bound = true
            return this
        }
        override fun releaseService() { bound = false }
        override fun probe() = "0\nOnly non-protected VMs are supported."
        override fun diskCapacity(instance: String) = 0
        override fun deleteDisk(instance: String) = error("Not a persistent VM")
        override fun stop() = close()
        override fun destroy() = close()
        override fun close() { socket?.close() }

        override fun start(instance: String, memoryMiB: Int, diskGiB: Int, matchHost: Boolean,
                           internet: Boolean, console: ParcelFileDescriptor) {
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
