package io.github.cordihost

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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
                    host.awakeFor(AwakeTime.HALF_HOUR)
                    host.start()
                    host.stop()
                }
                compose.waitUntil(15000) { host.state.value.phase == Phase.IDLE }
                assertEquals(PowerState(), host.power.state.value)
            }
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF && !machine.bound }
            compose.runOnUiThread { host.awakeFor(AwakeTime.TWO_HOURS) }
            compose.onNodeWithText("启动到终端").performClick()
            compose.waitUntil(15000) { host.state.value.phase == Phase.FAILED }
            assertEquals(PowerState(), host.power.state.value)
            assertEquals("模拟设备拒绝创建虚拟机", host.state.value.error)
            assertEquals(Backend.AVF, host.state.value.backend)
            compose.onNodeWithText("自动").performClick()
            compose.waitUntil(15000) { host.state.value.selection == Backend.AVF }
            compose.runOnUiThread { host.awakeFor(AwakeTime.HALF_HOUR) }
            compose.onNodeWithText("启动到终端").performClick()
            compose.waitUntil(20000) { host.state.value.phase == Phase.ACTIVE }
            assertTrue(host.power.state.value.awake)
            assertEquals(AwakeTime.HALF_HOUR, host.power.state.value.duration)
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
            assertEquals(4, host.state.value.fixedCpuLimit)
            compose.onNodeWithContentDescription("环境设置").performClick()
            compose.onNodeWithText("CPU 拓扑").performClick()
            compose.onNodeWithText("2 核").performClick()
            assertEquals(2, host.state.value.cpuCount)
            compose.onNodeWithContentDescription("返回工作区").performClick()
            compose.onNodeWithText("启动到终端").performClick()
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
            assertOutput(host, "test \"$(nproc)\" = 2 && echo CPU-''PASS", "CPU-PASS")
            assertOutput(host, "getent ahostsv4 deb.debian.org >/dev/null && echo DNS-''PASS", "DNS-PASS")
            verifyTcpDns(host)
            assertOutput(host, "curl --noproxy '*' -4 -fsSI --max-time 42 https://deb.debian.org/debian/ >/dev/null && echo TLS-''PASS", "TLS-PASS")
            assertOutput(host, "curl -x http://127.0.0.1:3128 -fsSI --max-time 40 https://deb.debian.org/debian/ >/dev/null && echo PROXY-''PASS", "PROXY-PASS")
            assertOutput(host, "echo persisted > ~/cordihost-test && echo DISK-''OK", "DISK-OK")
            checkConsoleBytes(checkNotNull(host.activeFiles))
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
            compose.runOnUiThread {
                compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            compose.waitUntil(15000) { context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
            compose.onNodeWithContentDescription("图形桌面").performClick()
            compose.waitUntil(150000) {
                host.desktop.value?.let { it.width == 1440 && it.height == 640 } == true ||
                    host.state.value.desktopError != null
            }
            assertNotNull(host.state.value.desktopError, host.desktop.value)
            assertOutput(host, "until test -e /tmp/cordi-xterm-ready; do sleep 1; done; echo XTERM-''READY", "XTERM-READY")
            waitForDesktop(host)
            compose.onNodeWithContentDescription("Linux 桌面").performTouchInput {
                val scale = minOf(width / 1440f, height / 640f)
                click(androidx.compose.ui.geometry.Offset(center.x - (720 - 512) * scale, center.y))
            }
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
            val desktopChecks = DesktopChecks(compose, host) { command, expected -> assertOutput(host, command, expected) }
            try {
                desktopChecks.checkPointerAndKeyboard()
                desktopChecks.checkLauncher()
            } catch (failure: Throwable) {
                captureDiagnostic("desktop-debug.png")
                throw failure
            }
            verifyDebianTabs(host)
            val preview = runCatching { verifyPreview(host) }
            preview.exceptionOrNull()?.let { android.util.Log.e("CordiCheck", "Preview failed", it) }
            verifyAndroidAgent(host)
            preview.getOrThrow()
            verifyTraffic()
            try {
                desktopChecks.checkSoftwareInstall()
            } catch (failure: Throwable) {
                captureDiagnostic("desktop-debug.png")
                throw failure
            }
            val performance = host.performance.snapshot()
            android.util.Log.i("CordiCheck", "Shared console $performance")
            assertTrue(performance.binary && !performance.separateDisplay && !performance.separateFiles)
            assertTrue(performance.patches > 0)
            assertTrue(performance.texture.swaps > 0 && performance.texture.rebuilds >= 3)
            assertTrue(performance.texture.uploads > performance.texture.rebuilds)
            assertTrue("watch-v1" in host.state.value.guestCapabilities)
            compose.onNodeWithContentDescription("停止会话").performClick()
            compose.onNodeWithText("停止").performClick()
            compose.waitUntil(50000) { host.state.value.phase == Phase.IDLE && !machine.bound }
        } finally {
            compose.runOnUiThread {
                host.stop()
                host.cpu(RuntimePolicy.MATCH_HOST)
                host.networkMode(NetworkMode.OFFLINE)
                host.preference(Preference.AUTO)
            }
        }
    }

    private fun verifyDebianTabs(host: HostController) {
        val original = host.terminal
        compose.onNodeWithContentDescription("新建终端").performClick()
        compose.waitUntil(12000) { host.tabs.value.items == listOf(1, 2) && host.tabs.value.selectedId == 2 }
        assertNotSame(original, host.terminal)
        assertOutput(host, "cd /tmp && test -t 0 && echo OTHER-''TTY", "OTHER-TTY")
        compose.onNodeWithText("终端 1").performClick()
        assertSame(original, host.terminal)
        assertOutput(host, "test \"\$PWD\" = /home/cordi && echo SAME-''DIRECTORY", "SAME-DIRECTORY")
        compose.onNodeWithText("终端 2").performClick()
        assertOutput(host, "test \"\$PWD\" = /tmp && echo SECOND-''DIRECTORY", "SECOND-DIRECTORY")
        compose.runOnUiThread { host.keys("exit\r") }
        compose.waitUntil(10000) { host.tabs.value.items == listOf(1) && host.tabs.value.selectedId == 1 }
        compose.runOnUiThread { host.keys("exit\r") }
        compose.waitUntil(10000) { host.tabs.value.items.isEmpty() }
        assertTrue(host.state.value.workstation)
        compose.onNodeWithContentDescription("图形桌面").performClick()
        compose.waitUntil(15000) { host.desktop.value != null }
        compose.onNodeWithContentDescription("返回终端").performClick()
        compose.onNodeWithText("打开新终端").performClick()
        compose.waitUntil(12000) { host.tabs.value.items == listOf(3) && host.tabs.value.selectedId == 3 }
        assertOutput(host, "test -s 'Share/旅行手记.txt' && echo REOPENED-''TTY", "REOPENED-TTY")
    }

    private fun verifyTcpDns(host: HostController) {
        // Ask the configured virtual resolver for deb.debian.org twice on
        // one TCP socket. Check the response IDs, QR bit and answer counts.
        val script = "import socket; " +
            "q=bytes.fromhex(\"434801000001000000000000036465620664656269616e036f72670000010001\"); " +
            "s=socket.create_connection((\"198.18.0.2\",53),15); f=s.makefile(\"rb\"); " +
            "s.sendall((len(q).to_bytes(2,\"big\")+q)*2); " +
            "answers=[f.read(int.from_bytes(f.read(2),\"big\")) for _ in range(2)]; " +
            "assert all(a[:2]==q[:2] and a[2]&128 and int.from_bytes(a[6:8],\"big\") for a in answers)"
        assertOutput(host, "python3 -c '$script' && echo DNSTCP-''PASS", "DNSTCP-PASS")
    }

    private fun verifyTraffic() {
        compose.onNodeWithContentDescription("返回工作区").performClick()
        compose.onNodeWithContentDescription("环境设置").performClick()
        compose.waitUntil(12000) {
            compose.onAllNodesWithText("本次公网收发量").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("添加映射").performScrollTo()
        // Settings use one compact vertical column on phones. Scroll each
        // assertion target into view instead of relying on the old wide layout.
        compose.onNodeWithText("公网接口已启动").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("本次公网收发量").performScrollTo().assertIsDisplayed()
        captureRenderedScreen("traffic.png")
        compose.onNodeWithContentDescription("返回工作区").performClick()
        compose.onNodeWithText("进入终端").performClick()
    }

    private fun verifyPreview(host: HostController) {
        val page = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width"><title>CordiHost preview</title><style>body{background:#101416;color:#eaf6f4;padding:12vw 6vw;font:17px sans-serif}h1{font-size:28px}p{color:#8bebca}pre{line-height:1.6}</style><p>127.0.0.1:18765</p><h1>Hello from Debian</h1>"""
        assertOutput(host, "mkdir -p ~/preview && cp ~/cordihost-test ~/preview/ && " +
            "cp 'Share/测试项目 01.bin' ~/preview/asset.bin && echo '$page' > ~/preview/index.html && " +
            "echo '<pre>' >> ~/preview/index.html && uname -sm >> ~/preview/index.html && " +
            "python3 --version >> ~/preview/index.html && echo '</pre>' >> ~/preview/index.html && echo PAGE-''OK", "PAGE-OK")
        compose.runOnUiThread {
            host.keys("python3 -m http.server 8765 --bind 127.0.0.1 --directory ~/preview >/tmp/preview.log 2>&1 &\r")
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
        try {
            val before = checkNotNull(host.networkUsage())
            verifyPreviewTransfers()
            val after = checkNotNull(host.networkUsage())
            assertEquals(before.sent, after.sent)
            assertEquals(before.received, after.received)
            verifyInAppWebUi()
            verifyBrowser()
        } finally {
            compose.onNodeWithContentDescription("关闭映射 18765").performClick()
            compose.onNodeWithContentDescription("返回").performClick()
        }
        assertTrue(host.state.value.previews.isEmpty())
        assertTrue(runCatching { Socket("127.0.0.1", 18765).close() }.isFailure)
    }

    private fun verifyInAppWebUi() {
        compose.onNodeWithContentDescription("全屏打开端口 18765").performClick()
        val root = compose.activity.window.decorView
        val rendered = AtomicReference("false")
        compose.waitUntil(30000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "document.body.innerText.includes('Hello from Debian') && " +
                        "document.body.innerText.includes('aarch64')",
                    rendered::set
                )
            }
            rendered.get() == "true"
        }
        compose.onNodeWithContentDescription("本地 Web UI").assertIsDisplayed()
        captureRenderedScreen("web-ui.png")
        compose.onNodeWithContentDescription("显示 Web UI 工具栏").performClick()
        compose.onNodeWithContentDescription("刷新 Web UI").performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("http://127.0.0.1:18765/").assertIsDisplayed()
        android.util.Log.i("CordiCheck", "Verified in-app full-screen WebView on the mapped guest port")
    }

    private fun verifyPreviewTransfers() = runBlocking(Dispatchers.IO) {
        // A site issues several parallel requests. Exercise more than a
        // full credit window, including a client half-closing its upload.
        val expected = ByteArray(327_681) { (it % 251).toByte() }
        listOf(false, true).map { halfClose ->
            async {
                Socket("127.0.0.1", 18765).use { client ->
                    client.soTimeout = 30000
                    client.getOutputStream().write("GET /asset.bin HTTP/1.0\r\nHost: localhost\r\n\r\n".toByteArray())
                    if (halfClose) client.shutdownOutput()
                    val data = client.getInputStream().readBytes()
                    val offset = data.size - expected.size
                    assertTrue("Truncated asset, received ${data.size} bytes", offset in 4..4096)
                    val header = String(data, 0, offset, Charsets.US_ASCII)
                    assertTrue(header, header.contains("200 OK") && header.endsWith("\r\n\r\n"))
                    assertArrayEquals(expected, data.copyOfRange(offset, data.size))
                }
            }
        }.awaitAll()
        android.util.Log.i("CordiCheck", "Verified parallel preview downloads and TCP half-close")
    }

    private fun verifyBrowser() {
        val browser = test.context.packageName
        val observed = AtomicReference<String?>()
        // Keep the production ACTION_VIEW intent intact apart from directing
        // it to the second test APK instead of relying on installed browsers.
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_VIEW) {
                    observed.set(intent.dataString)
                    intent.setClassName(browser, "io.github.cordihost.test.LoopbackBrowser")
                }
                return null
            }
        }
        test.addMonitor(monitor)
        var active: String? = null
        try {
            compose.onNodeWithContentDescription("在浏览器打开端口 18765").performClick()
            assertEquals("http://127.0.0.1:18765/", observed.get())
            val until = SystemClock.elapsedRealtime() + 45000
            do {
                SystemClock.sleep(220)
                val root = test.uiAutomation.rootInActiveWindow ?: continue
                active = root.packageName?.toString()
                if (active == browser && root.findAccessibilityNodeInfosByText("CordiHost preview")
                    .any { it.isVisibleToUser && it.text?.toString() == "CordiHost preview" }) {
                    captureRenderedScreen("browser.png")
                    return
                }
            } while (SystemClock.elapsedRealtime() < until)
            captureDiagnostic("browser-debug.png")
            fail("Missing Debian title in $browser, active window $active")
        } finally {
            test.removeMonitor(monitor)
            if (active == browser) {
                test.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").use {
                    ParcelFileDescriptor.AutoCloseInputStream(it).use { input -> input.readBytes() }
                }
                compose.waitUntil(15000) {
                    test.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
                }
            }
        }
    }

    private fun verifyAndroidAgent(host: HostController) {
        assertOutput(host, "cordi dirs >/dev/null 2>&1 || echo DENIED-''PASS", "DENIED-PASS")
        compose.onNodeWithContentDescription("Agent 与目录").performClick()
        compose.onNodeWithContentDescription("允许本次会话访问 Android 工具").performClick()
        assertTrue(host.state.value.bridgeEnabled)
        compose.onNodeWithContentDescription("返回").performClick()
        assertOutput(host, "cordi status | grep -q AVF && echo ANDROID-''STATUS", "ANDROID-STATUS")
        val traffic = """import json,sys; t=json.load(sys.stdin)["publicTraffic"]; assert t["sentBytes"]>0 and t["receivedBytes"]>0 and t["systemDnsQueries"]>=3"""
        assertOutput(host, "cordi status | python3 -c '$traffic' && echo TRAFFIC-''PASS", "TRAFFIC-PASS")
        assertOutput(host, """echo '{"jsonrpc":"2.0","id":7,"method":"tools/list"}' | cordi mcp | grep -q android_pull && echo MCP-''OK""", "MCP-OK")
        compose.runOnUiThread { host.keys("cordi send 'CordiHost approval test' || touch /tmp/denied\r") }
        compose.waitUntil(15000) { host.agent.activity.value?.prompt != null }
        compose.onNodeWithText("CordiHost approval test").assertIsDisplayed()
        captureRenderedScreen("consent.png")
        compose.onNodeWithText("拒绝").performClick()
        assertOutput(host, "test -f /tmp/denied && echo CONSENT-''OK", "CONSENT-OK")
        TestFolderPicker.name?.let { verifyProjectFolder(host, it) }
        compose.runOnUiThread { host.enableBridge(false) }
    }

    private fun verifyProjectFolder(host: HostController, label: String) {
        val folders = host.agent.folders
        fun select(write: Boolean): String {
            if (write) compose.onNodeWithContentDescription("允许在所选目录中新建文件").performScrollTo().performClick()
            compose.onNodeWithText("选择手机目录").performScrollTo().performClick()
            TestFolderPicker.allowFixture(label)
            compose.waitUntil(15000) {
                folders.state.value.grants.any { it.label == label && it.writable == write }
            }
            return folders.state.value.grants.single { it.label == label }.alias
        }
        compose.onNodeWithContentDescription("Agent 与目录").performClick()
        val alias = select(false)
        assertOutput(host, "cordi write $alias/blocked.txt denied 2>&1 | grep -q 只读 && echo READONLY-''OK", "READONLY-OK")
        assertOutput(host, "cordi pull $alias/Project project && test -s Share/project/src/cordi.c && echo PULL-''OK", "PULL-OK")
        assertEquals(alias, select(true))
        compose.onNodeWithText("读取和新建").performScrollTo().assertIsDisplayed()
        captureRenderedScreen("folder.png")
        assertOutput(host, "echo from-debian > Share/project/new.txt && cordi push project $alias/result && echo PUSH-''OK", "PUSH-OK")
        assertOutput(host, "cordi write $alias/result/new.txt conflict >/dev/null 2>&1 || echo CONFLICT-''OK", "CONFLICT-OK")
        val read = """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"android_read","arguments":{"remote":"$alias/result/说明.txt"}}}"""
        assertOutput(host, "echo '$read' | cordi mcp | grep -q 来自手机 && echo MCPREAD-''OK", "MCPREAD-OK")
        val grant = folders.state.value.grants.single { it.label == label }
        compose.onNodeWithText("移除").performScrollTo().performClick()
        compose.onNode(hasText("移除") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntil(15000) { grant !in folders.state.value.grants }
        assertFalse(context.contentResolver.persistedUriPermissions.any { it.uri == grant.uri })
        assertOutput(host, "cordi ls $alias >/dev/null 2>&1 || echo REVOKE-''OK", "REVOKE-OK")
        compose.onNodeWithContentDescription("返回").performClick()
    }

    // The 1024 x 640 XTerm fixture has a banner at y=120 and a prompt at y=170.
    // Both are already visible before input. Look for the next lines in the
    // guest bitmap and independently in the letterboxed Android screenshot.
    private fun hasCommandOutput(bitmap: Bitmap, bounds: Rect): Boolean {
        val scale = minOf(bounds.width / 1440f, bounds.height / 640f)
        val left = (bounds.center.x - 660f * scale).toInt()
        val top = (bounds.center.y - 132f * scale).toInt()
        val width = (620 * scale).toInt()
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
        var previous: DesktopFrame? = null
        var ready = false
        while (SystemClock.elapsedRealtime() < deadline) {
            // A real-time sleep alone does not execute delay() in a LaunchedEffect
            // under the Compose test dispatcher. Let the UI request new frames.
            compose.mainClock.advanceTimeBy(210)
            SystemClock.sleep(180)
            val frame = host.desktop.value ?: continue
            if (frame.width != 1440 || frame.height != 640 || frame === previous) continue
            previous = frame
            val decoded = frame.snapshot()
            ready = if (afterInput) {
                hasCommandOutput(decoded, Rect(0f, 0f, frame.width.toFloat(), frame.height.toFloat()))
            } else {
                decoded.getPixels(region, 0, 620, 60, 95, 620, 160)
                region.count { Color.green(it) > 150 } > 250
            }
            if (ready) break
        }
        previous?.snapshot()?.let { image ->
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
            if (text.contains(expected)) {
                android.util.Log.i("CordiCheck", "Confirmed $expected")
                return
            }
            SystemClock.sleep(150)
        }
        fail("No $expected in ${text.takeLast(800)}")
    }

    /** Only the test APK uses the emulator's alias for the runner loopback. */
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
        override fun fixedCpuLimit() = 4
        override fun deleteDisk(instance: String) = error("Not a persistent VM")
        override fun stop() = close()
        override fun destroy() = close()
        override fun close() { socket?.close() }
        override fun setDisplaySurface(surface: Surface) = Unit
        override fun clearDisplaySurface() = Unit

        override fun startGfxstream(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                                    internet: Boolean, width: Int, height: Int, dpi: Int,
                                    refreshRate: Int, console: ParcelFileDescriptor) =
            start(instance, memoryMiB, diskGiB, cpuCount, internet, console)

        override fun startProtected(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                                    internet: Boolean, console: ParcelFileDescriptor) =
            error("Protected VM is not part of the unprotected QEMU fixture")

        override fun start(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                           internet: Boolean, console: ParcelFileDescriptor) {
            check(!reject) { "模拟设备拒绝创建虚拟机" }
            check(cpuCount == 2 && memoryMiB == 1536 && diskGiB == 16 && internet) {
                "Resource request differs from the QEMU fixture"
            }
            val link = Socket("10.0.2.2", 14765).apply { tcpNoDelay = true }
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
