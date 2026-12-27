package io.github.cordihost

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.core.content.IntentCompat
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

/** End-to-end Android input and rendering checks against the ARM desktop. */
internal class DesktopChecks(
    private val compose: AndroidComposeTestRule<*, MainActivity>,
    private val host: HostController,
    private val shell: (String, String) -> Unit
) {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext
    private fun surface() = compose.onNodeWithContentDescription("Linux 桌面")
    private fun button(label: String) = compose.onNodeWithContentDescription(label).performClick()

    private fun until(label: String, timeout: Long = 90000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (SystemClock.elapsedRealtime() < end) {
            compose.mainClock.advanceTimeBy(210)
            if (condition()) {
                Log.i("CordiCheck", "Desktop confirmed $label")
                return
            }
            SystemClock.sleep(240)
        }
        fail("No $label, ${host.state.value.desktopError}, windows=${host.windows.value.map { it.program }}")
    }

    private fun window(program: String, id: Long? = null): DesktopWindow {
        var found: DesktopWindow? = null
        until("active $program", 150000) {
            compose.runOnUiThread { host.requestWindows() }
            found = host.windows.value.firstOrNull {
                it.active && it.program.contains(program, true) && (id == null || it.id == id)
            }
            found != null
        }
        return checkNotNull(found)
    }

    private fun frame(width: Int, height: Int) {
        until("$width x $height") { host.desktop.value?.let { it.width == width && it.height == height } == true }
        compose.waitForIdle()
        surface().assertIsDisplayed()
    }

    private fun repaint() {
        val previous = host.desktop.value
        compose.runOnUiThread { host.requestFrame(true) }
        until("frame update") { host.desktop.value != null && host.desktop.value !== previous }
    }

    private fun key(code: Int, ctrl: Boolean = false, alt: Boolean = false) {
        val modifiers = (if (ctrl) KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON else 0) or
            (if (alt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0)
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, modifiers, -1, 0,
                0, InputDevice.SOURCE_KEYBOARD)
            assertTrue("Failed to inject key $code", test.uiAutomation.injectInputEvent(event, true))
        }
    }

    private fun mouse(action: Int, pressed: Int, x: Float = 0f, scroll: Float = 0f, meta: Int = 0) {
        val bounds = surface().fetchSemanticsNode().boundsInWindow
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = bounds.center.x + bounds.height * x
            y = bounds.center.y
            pressure = if (pressed == 0) 0f else 1f
            size = 1f
            setAxisValue(MotionEvent.AXIS_VSCROLL, scroll)
        }
        val now = SystemClock.uptimeMillis()
        val motion = MotionEvent.obtain(now, now, action, 1, arrayOf(props), arrayOf(coords), meta,
            pressed, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        try {
            compose.runOnUiThread {
                if (action == MotionEvent.ACTION_SCROLL || action == MotionEvent.ACTION_HOVER_MOVE) {
                    compose.activity.dispatchGenericMotionEvent(motion)
                } else compose.activity.dispatchTouchEvent(motion)
            }
        } finally {
            motion.recycle()
        }
    }

    fun checkPointerAndKeyboard() {
        val fixture = test.context.assets.open("pointer-fixture.py").use { it.readBytes() }
        val script = Base64.getEncoder().encodeToString(fixture)
        shell("echo '$script' | base64 -d >/tmp/pointer.py; python3 /tmp/pointer.py >/tmp/event-log 2>&1 & " +
            "for i in {1..30}; do test -s /tmp/pointer-events && break; sleep 1; done; " +
            "grep -q ready /tmp/pointer-events && echo EVENT-''READY", "EVENT-READY")
        surface().performTouchInput {
            click(center)
            longClick(center, 900L)
        }
        mouse(MotionEvent.ACTION_HOVER_MOVE, 0)
        mouse(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY)
        mouse(MotionEvent.ACTION_MOVE, MotionEvent.BUTTON_PRIMARY, x = .12f)
        mouse(MotionEvent.ACTION_UP, 0, x = .12f)
        mouse(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_SECONDARY)
        mouse(MotionEvent.ACTION_UP, 0)
        mouse(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_TERTIARY)
        mouse(MotionEvent.ACTION_UP, 0)
        mouse(MotionEvent.ACTION_SCROLL, 0, scroll = 1f)
        mouse(MotionEvent.ACTION_SCROLL, 0, scroll = -1f)
        mouse(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, meta = KeyEvent.META_CTRL_ON)
        mouse(MotionEvent.ACTION_UP, 0, meta = KeyEvent.META_CTRL_ON)
        mouse(MotionEvent.ACTION_SCROLL, 0, scroll = 1f, meta = KeyEvent.META_SHIFT_ON)
        surface().performTouchInput {
            click(center)
            advanceEventTime(55)
            click(center + Offset(5f, 3f))
        }
        val sequence = "ready +1 -1 +3 -3 +1 drag -1 +3 -3 +2 -2 +4 -4 +5 -5 C+1 C-1 S+4 S-4 +1 -1 +1 -1"
        shell("for i in {1..10}; do test \$(wc -l < /tmp/pointer-events) -ge 23 && break; sleep 1; done; " +
            "touch /tmp/pointer-done; until test -e /tmp/pointer-closed; do sleep 0.2; done; " +
            "cat /tmp/pointer-events; test \"\$(xargs </tmp/pointer-events)\" = '$sequence' " +
            "&& test \$(tail -2 /tmp/pointer-positions | sort -u | wc -l) -eq 1 " +
            "&& echo MOUSE-TOUCH-''PASS", "MOUSE-TOUCH-PASS")
        button("全屏")
        compose.onNodeWithContentDescription("显示工具栏").assertIsDisplayed()
        repaint()
        captureRenderedScreen("desktop-fullscreen.png")
        button("显示工具栏")
        compose.waitForIdle()
        frame(1440, 640)
        val share = checkNotNull(host.activeFiles)
        val file = "旅行手记.txt"
        val activity = compose.activity
        val original = activity.intent
        val incoming = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_SEND)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, "draft")
        compose.runOnUiThread {
            test.callActivityOnNewIntent(activity, incoming)
            activity.intent = original
        }
        until("Android text import dialog", 10000) {
            compose.onAllNodesWithText("导入").fetchSemanticsNodes().isNotEmpty()
        }
        val entry = compose.onNode(hasSetTextAction())
        entry.performScrollTo().performTextReplacement("../note")
        compose.onNodeWithText("导入").assertIsNotEnabled()
        entry.performTextReplacement(file.removeSuffix(".txt"))
        compose.onNodeWithText("导入").assertIsEnabled().performClick()
        until("named Android text in Share", 15000) {
            val status = host.exchange.state.value
            status.working == null && status.items.any { it.name == file && it.bytes == 5L }
        }
        compose.onNodeWithContentDescription("更多操作 · $file").performScrollTo().performClick()
        compose.onNodeWithText("用 Mousepad 编辑").performScrollTo().performClick()
        surface().assertIsDisplayed()
        val editor = window("Mousepad")
        until("document loaded") {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any { it.id == editor.id && it.title.contains("旅行手记") }
        }
        repaint()
        key(KeyEvent.KEYCODE_A, ctrl = true)
        button("桌面输入")
        val text = "晨光穿过松林，湖面起了薄雾。"
        compose.onNode(hasSetTextAction()).performTextInput(text)
        button("桌面输入")
        button("桌面输入")
        compose.onNode(hasSetTextAction()).assertTextContains(text)
        compose.onNodeWithText("发送").performClick()
        button("桌面输入")
        compose.waitForIdle()
        until("edited buffer") {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any { it.id == editor.id && it.title.contains('*') }
        }
        key(KeyEvent.KEYCODE_2)
        key(KeyEvent.KEYCODE_0)
        key(KeyEvent.KEYCODE_2)
        key(KeyEvent.KEYCODE_6)
        key(KeyEvent.KEYCODE_S, ctrl = true)
        val expected = text + "2026"
        // Ctrl+S queues a save. Listing the five-byte draft and then
        // opening its replacement correctly trips the transfer length guard.
        // Wait for the same edited document to lose its modified marker.
        until("Mousepad completed save", 40000) {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any {
                it.id == editor.id && it.title.contains(file) && !it.title.contains('*')
            }
        }
        runBlocking {
            val saved = share.find(file)
            val result = ByteArrayOutputStream()
            share.get(saved, result) {}
            assertEquals(saved.bytes, result.size().toLong())
            assertEquals(expected, result.toString("UTF-8").removeSuffix("\n").removeSuffix("\r"))
        }
        Log.i("CordiCheck", "Desktop confirmed saved Chinese text and keyboard digits")
        repaint()
        captureRenderedScreen("desktop-editor.png")
        key(KeyEvent.KEYCODE_A, ctrl = true)
        key(KeyEvent.KEYCODE_C, ctrl = true)
        button("剪贴板")
        compose.onNodeWithText("Linux → 手机剪贴板").performClick()
        until("clipboard preview", 18000) {
            compose.onAllNodesWithText(expected, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        captureRenderedScreen("desktop-clipboard.png")
        compose.onNodeWithText("复制").performClick()
        compose.waitForIdle()
        compose.runOnUiThread {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim())
        }
        compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        compose.waitUntil(15000) { context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
        frame(720, 1200)
        window("Mousepad", editor.id)
        // Let the Android system clipboard overlay disappear after rotation.
        SystemClock.sleep(3500)
        repaint()
        captureRenderedScreen("desktop-portrait.png")
        checkFileActions(file, expected)
    }

    private fun showSharedFile(name: String) {
        assertTrue(host.state.value.desktopDocuments)
        assertFalse(host.state.value.bridgeEnabled)
        button("文件交换")
        val more = "更多操作 · $name"
        until("desktop exchange lists the saved file", 15000) {
            compose.onAllNodesWithContentDescription(more).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("在桌面查看共享目录").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription(more).performScrollTo().performClick()
    }

    /** Inspect the chooser before Android starts any other application.
     * Both Android actions use the real text saved by Mousepad in Debian. */
    private fun checkFileActions(name: String, expected: String) {
        assertFalse(host.state.value.bridgeEnabled)
        val chooser = AtomicReference<Intent?>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        test.addMonitor(monitor)
        try {
            showSharedFile(name)
            val more = "更多操作 · $name"
            compose.onNodeWithText("文件操作").assertIsDisplayed()
            captureRenderedScreen("desktop-file-copy.png")
            compose.onNodeWithText("取消").performClick()
            assertNull(chooser.get())
            val copies = mutableSetOf<Uri>()
            for ((label, action) in listOf("用手机应用打开" to Intent.ACTION_VIEW, "分享副本" to Intent.ACTION_SEND)) {
                compose.onNodeWithContentDescription(more).performScrollTo().performClick()
                compose.onNodeWithText(label).performScrollTo().performClick()
                until("individual $action copy", 18000) {
                    chooser.get() != null && host.exchange.state.value.working == null
                }
                val outer = checkNotNull(chooser.getAndSet(null))
                val intent = checkNotNull(IntentCompat.getParcelableExtra(outer, Intent.EXTRA_INTENT, Intent::class.java))
                assertEquals(action, intent.action)
                assertEquals("text/plain", intent.type)
                val forbidden = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                for (part in listOf(outer, intent)) {
                    assertEquals(0, part.flags and forbidden)
                    assertTrue(part.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                }
                val uri = checkNotNull(if (action == Intent.ACTION_VIEW) intent.data else
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                assertTrue(copies.add(uri))
                assertEquals("content", uri.scheme)
                assertEquals(context.packageName + ".handoff", uri.authority)
                assertEquals(name, uri.lastPathSegment)
                assertEquals(1, intent.clipData!!.itemCount)
                assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
                val value = context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText().trim() }
                assertEquals(expected, value)
                assertFalse(host.state.value.bridgeEnabled)
            }
            compose.onNodeWithText("关闭").performClick()
        } finally {
            test.removeMonitor(monitor)
        }
        surface().assertIsDisplayed()
    }

    fun checkLauncher() {
        button("桌面设置")
        compose.onNodeWithText("触控板").performClick()
        compose.onNodeWithText("触控板").assertIsSelected()
        captureRenderedScreen("desktop-settings.png")
        compose.onNodeWithText("性能统计").performScrollTo().performClick()
        val timing = compose.onNodeWithText("解码与合成", substring = true)
        timing.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("二进制传输 · 共享控制台").performScrollTo().assertIsDisplayed()
        captureRenderedScreen("desktop-performance.png")
        compose.onNodeWithText("完成").performClick()
        surface().performTouchInput { swipe(center, center + Offset(64f, 70f), 500L) }
        button("桌面设置")
        compose.onNodeWithText("直接触屏").performClick()
        compose.onNodeWithText("直接触屏").assertIsSelected()
        compose.onNodeWithText("完成").performClick()
        button("桌面应用")
        compose.onNodeWithText("桌面应用").assertIsDisplayed()
        compose.onNodeWithText("全部应用").assertExists()
        captureRenderedScreen("desktop-picker.png")
        // The dock and the dialog both name the file manager.
        compose.onNode(hasText("文件") and hasAnyAncestor(isDialog())).performClick()
        window("Thunar")
        until("painted folder icons") {
            host.desktop.value?.snapshot()?.let(::visibleFolders) == true
        }
        captureRenderedScreen("desktop-files.png", ::visibleFolders)
        checkGraphicsSwitch()
        checkPresentation(compose, host, shell)
        compose.onNodeWithText("图片").performClick()
        window("Ristretto")
        until("painted photo and thumbnail") {
            host.desktop.value?.snapshot()?.let { !visibleFolders(it) &&
                colors(it) { r, g, b -> g - r > 25 && g > 65 && b > 70 } > 3600 &&
                pixels(it, 8, 111, 52, 75) { r, g, b -> g-r > 25 && g in 60..180 && b > 60 } > 650 } == true
        }
        captureRenderedScreen("desktop-images.png")
        compose.onNodeWithText("软件中心").performClick()
        window("CordiSoftware")
        until("software center buttons") {
            host.desktop.value?.snapshot()?.let { colors(it) { r, g, b -> g > 200 && b in 150..225 && r in 85..170 && g-r > 65 } > 125 } == true
        }
        captureRenderedScreen("desktop-software.png") { bitmap ->
            colors(bitmap) { r, g, b -> g > 200 && b in 150..225 && r in 85..170 && g-r > 65 } > 105
        }
        button("切换窗口")
        until("switcher contains editor", 10000) {
            compose.onAllNodesWithText("Mousepad").fetchSemanticsNodes().isNotEmpty()
        }
        captureRenderedScreen("desktop-windows.png")
        val notes = host.windows.value.first { it.program == "Mousepad" }
        fun change(label: String, predicate: (DesktopWindow) -> Boolean) {
            compose.onNodeWithContentDescription("$label · ${notes.title}").performScrollTo().performClick()
            until("$label Mousepad") {
                compose.runOnUiThread { host.requestWindows() }
                host.windows.value.any { it.id == notes.id && predicate(it) }
            }
        }
        change("最大化") { it.active && it.maximized }
        // IceWM updates the window state before GTK has painted its new area.
        fun filled(bitmap: Bitmap) = colors(bitmap) { r, g, b ->
            r in 42..49 && g in 42..49 && b in 42..49
        } > 18000
        until("maximized editor body") { host.desktop.value?.snapshot()?.let(::filled) == true }
        repaint()
        captureRenderedScreen("desktop-maximized.png", ::filled)
        button("切换窗口")
        change("还原") { it.active && !it.maximized }
        button("切换窗口")
        change("最小化") { it.minimized }
        button("切换窗口")
        compose.onNodeWithText("Mousepad").performScrollTo().performClick()
        window("Mousepad", notes.id)
        val previous = host.windows.value.map { it.id }
        key(KeyEvent.KEYCODE_T, ctrl = true, alt = true)
        until("Ctrl+Alt+T starts a new graphical shell") {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any { it.active && it.program == "XTerm" && it.id !in previous }
        }
        button("返回终端")
    }

    private fun checkGraphicsSwitch() {
        val run = host.state.value.runId
        val meter = host.performance
        until("OpenGL ES compositing") { meter.graphics.value.active }
        val before = meter.snapshot().texture
        assertFalse(before.graphics.fallback)
        assertTrue(before.graphics.driver.isNotBlank())
        button("桌面设置")
        compose.onNodeWithText("GPU 优先").performScrollTo().assertIsSelected()
        compose.onNodeWithText("上次绘制", substring = true).performScrollTo().assertIsDisplayed()
        captureRenderedScreen("desktop-graphics.png")
        compose.onNodeWithText("兼容模式").performScrollTo().performClick()
        compose.onNodeWithText("兼容模式").assertIsSelected()
        compose.onNodeWithText("完成").performClick()
        until("manual Canvas switch") { !host.state.value.preferGles && !meter.graphics.value.active }
        captureRenderedScreen("desktop-compatibility.png", ::visibleFolders)
        button("桌面设置")
        compose.onNodeWithText("GPU 优先").performScrollTo().performClick()
        compose.onNodeWithText("完成").performClick()
        until("GLES restored on the same desktop") {
            val stats = meter.snapshot().texture
            stats.graphics.active && stats.rebuilds > before.rebuilds && stats.swaps > before.swaps
        }
        captureRenderedScreen("desktop-restored.png", ::visibleFolders)
        assertEquals(run, host.state.value.runId)
    }

    private inline fun colors(frame: Bitmap, selected: (Int, Int, Int) -> Boolean): Int {
        val image = Bitmap.createScaledBitmap(frame, 160, 240, true)
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        if (image !== frame) image.recycle()
        return pixels.count { selected(Color.red(it), Color.green(it), Color.blue(it)) }
    }

    private inline fun pixels(bitmap: Bitmap, x: Int, y: Int, w: Int, h: Int,
                              selected: (Int, Int, Int) -> Boolean): Int {
        if (bitmap.width < x+w || bitmap.height < y+h) return 0
        val data = IntArray(w*h)
        bitmap.getPixels(data, 0, w, x, y, w, h)
        return data.count { selected(Color.red(it), Color.green(it), Color.blue(it)) }
    }

    /** Exercise the same visible transactions the GTK front end launches.
     * These run only in the disposable runner VM, through the phone network. */
    fun checkSoftwareInstall() {
        shell("test ! -x /usr/bin/tree && test ! -x /usr/bin/geany && echo FRESH-''INDEX", "FRESH-INDEX")
        fun transaction(action: String, name: String) {
            val history = host.terminal
            var cursor = 0L
            while (true) cursor = history.after(cursor)?.first ?: break
            val command = "LC_ALL=C.UTF-8 cordi-software --transaction $action $name && echo SOFTWARE-''OK || echo SOFTWARE-''FAILED"
            compose.runOnUiThread { host.keys("$command\r") }
            val output = ByteArrayOutputStream()
            var acknowledged = false
            var approved = false
            val until = SystemClock.elapsedRealtime() + 600000
            while (SystemClock.elapsedRealtime() < until) {
                history.after(cursor)?.let {
                    cursor = it.first
                    output.write(it.second)
                    val text = output.toString("UTF-8")
                    // Only acknowledge APT installing these explicit fixtures
                    // in the disposable CI disk. The desktop never auto-approves.
                    if (!approved && name in setOf("tree", "geany") && "[Y/n]" in text) {
                        approved = true
                        compose.runOnUiThread { host.keys("y\r") }
                    }
                    if (!acknowledged && text.contains("按回车返回软件中心")) {
                        acknowledged = true
                        compose.runOnUiThread { host.keys("\r") }
                    }
                    if (text.contains("SOFTWARE-OK")) {
                        assertTrue(acknowledged)
                        if (action == "install" && name == "geany") {
                            assertTrue("Expected to reuse the verified APT index", text.contains("复用已验证的本地索引"))
                            Log.i("CordiCheck", "Reused the APT index for Geany")
                        }
                        Log.i("CordiCheck", "Debian package transaction $action $name passed")
                        return
                    }
                    if (text.contains("SOFTWARE-FAILED")) fail(text.takeLast(1400))
                }
                SystemClock.sleep(250)
            }
            fail("APT timed out, ${output.toString("UTF-8").takeLast(1400)}")
        }
        transaction("update", "index")
        transaction("source", "tree")
        shell("tree -L 1 Share | grep -q '旅行手记' && echo PACKAGE-''INSTALLED", "PACKAGE-INSTALLED")
        transaction("install", "geany")
        shell("test -x /usr/bin/geany && echo GEANY-''INSTALLED", "GEANY-INSTALLED")
        button("图形桌面")
        frame(720, 1200)
        button("切换窗口")
        compose.onNodeWithText("CordiSoftware").performScrollTo().performClick()
        window("CordiSoftware")
        repaint()
        key(KeyEvent.KEYCODE_F, ctrl = true)
        compose.runOnUiThread { assertTrue(host.sendDesktopText("geany", false)) }
        fun mint(r: Int, g: Int, b: Int) = g > 200 && b in 150..225 && r in 85..170 && g-r > 65
        until("filtered software center with the Geany launch button", 45000) {
            val bitmap = host.desktop.value?.snapshot() ?: return@until false
            if (bitmap.width != 720 || bitmap.height != 1200) return@until false
            // The installed application's mint Open button is immediately
            // left of Remove. On a fresh installation this column is empty.
            // Wait for the filter to remove other rows' Install buttons.
            pixels(bitmap, 453, 355, 110, 480, ::mint) > 1500 &&
                pixels(bitmap, 570, 355, 90, 480, ::mint) < 500
        }
        repaint()
        captureRenderedScreen("desktop-installed.png")
        key(KeyEvent.KEYCODE_ENTER)
        val editor = window("Geany")
        until("Geany replaces the catalogue") {
            host.desktop.value?.snapshot()?.let { pixels(it, 453, 355, 110, 480, ::mint) < 500 } == true
        }
        // Use short ASCII keystrokes. Unlike IME paste, they cannot put the
        // expected answer onto the clipboard before Geany copies it back.
        val first = "# CordiHost on Android"
        val second = "echo Hello from Debian 13"
        compose.runOnUiThread { assertTrue(host.sendDesktopText(first, false)) }
        key(KeyEvent.KEYCODE_ENTER)
        compose.runOnUiThread { assertTrue(host.sendDesktopText(second, false)) }
        key(KeyEvent.KEYCODE_A, ctrl = true)
        key(KeyEvent.KEYCODE_C, ctrl = true)
        until("read back two lines typed into the installed Geany editor", 60000) {
            val copied = runBlocking { host.readDesktopClipboard() }
            copied?.trim() == "$first\n$second"
        }
        window("Geany", editor.id)
        repaint()
        captureRenderedScreen("desktop-geany.png")
        Log.i("CordiCheck", "Downloaded Geany, refreshed the GTK catalogue and launched the installed desktop app")
        button("返回终端")
    }
}
