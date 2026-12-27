package io.github.cordihost

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.avf.GuestStore
import io.github.cordihost.host.*
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Run in its own instrumentation process. Both boots use the installed APK's
 * executable, guest assets, foreground service and production controller. */
class SoftwareSessionTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext
    private val application get() = context.applicationContext as DeviceTestApplication
    private val host get() = checkNotNull(application.guest)
    private lateinit var store: GuestStore

    @get:Rule(order = 0) val privateDisk: ExternalResource = object : ExternalResource() {
        private lateinit var scratch: File
        private val preferences = mutableSetOf<String>()

        override fun before() {
            // Redirect storage before constructing the controller. Even a failed
            // first boot must never open, resize or remove an existing volume.
            scratch = Files.createTempDirectory(context.noBackupFilesDir.toPath(), "software-test-").toFile()
            val isolated = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir() = scratch
                override fun getSharedPreferences(name: String, mode: Int) =
                    super.getSharedPreferences("${scratch.name}-$name".also { preferences.add(it) }, mode)
            }
            test.runOnMainSync { application.guest = HostController(isolated) }
            val prefs = isolated.getSharedPreferences("host", Context.MODE_PRIVATE)
            store = GuestStore(isolated, checkNotNull(prefs.getString("diskId", null)), scratch)
        }

        override fun after() {
            try {
                // Recovery only. Both successful boots must shut down normally.
                test.runOnMainSync { host.stop() }
                val deadline = SystemClock.elapsedRealtime() + 45000
                while (host.state.value.busy || host.state.value.deleting) {
                    check(SystemClock.elapsedRealtime() < deadline) { "Test VM still busy, retained its disk" }
                    if (host.state.value.ableToForceStop) test.runOnMainSync { host.forceStop() }
                    SystemClock.sleep(250)
                }
                store.delete()
                assertTrue("Unexpected files left in the private test directory", scratch.delete())
            } finally {
                test.runOnMainSync { application.guest = null }
                for (name in preferences) context.deleteSharedPreferences(name)
            }
        }
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    @Test fun apkBootsDebianDesktopAndReopensItsOwnDiskWithoutShizuku() {
        try {
            val emulator = File(context.applicationInfo.nativeLibraryDir, "libcordiqemu.so")
            assertTrue("Missing installed software backend", emulator.canExecute())
            await("empty software disk without Shizuku", 15000) {
                host.state.value.softwareCapacity == 0 && host.state.value.access == Access.MISSING
            }
            assertEquals(0, store.diskCapacity())
            val cpus = minOf(2, host.state.value.softwareCpuLimit)
            compose.runOnUiThread {
                host.preference(Preference.SOFTWARE)
                host.memory(1024)
                host.cpu(cpus)
                host.diskSize(4)
                host.networkMode(NetworkMode.OFFLINE)
            }
            compose.waitForIdle()
            captureRenderedScreen("software-home.png")
            assertFalse(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
            compose.runOnUiThread { host.awakeFor(AwakeTime.HALF_HOUR) }
            boot()
            assertTrue(host.power.state.value.awake)
            shell(". /etc/os-release && test -t 0 && printf '%s/%s %s %s:%s CPUs=%s %s %s\\n' " +
                "\"\$ID\" \"\$VERSION_ID\" \"$(uname -m)\" \"$(id -un)\" \"$(id -u)\" " +
                "\"$(nproc)\" \"$(tty)\" \"$(stty size)\"",
                Regex("""debian/13 aarch64 cordi:1000 CPUs=$cpus /dev/pts/\d+ [1-9]\d* [1-9]\d*"""))
            val marker = UUID.randomUUID().toString()
            shell("echo '$marker' > ~/persistent.txt && touch /tmp/first-boot && sync && echo DISK-''OK",
                Regex("DISK-OK"))
            terminalEvidence()
            desktopEvidence()
            val before = host.performance.snapshot().texture
            assertTrue(before.graphics.active)
            val awake = host.power.state.value
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            val requests = host.performance.snapshot().requests
            SystemClock.sleep(1500)
            assertEquals(requests, host.performance.snapshot().requests)
            assertEquals(awake, host.power.state.value)
            assertTrue(awake.awake)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            await("foreground GLES resume", 60_000) {
                val resumed = host.performance.snapshot().texture
                resumed.graphics.active && resumed.swaps > before.swaps
            }
            Log.i("CordiCheck", "QEMU kept running with notifications denied and desktop requests suspended")
            val stats = host.performance.snapshot()
            Log.i("CordiCheck", "QEMU display $stats")
            assertTrue("Guest missed the binary negotiation", stats.binary)
            assertTrue("Expected the dedicated private QEMU display", stats.separateDisplay)
            assertTrue("Expected the dedicated private QEMU file replies", stats.separateFiles)
            assertTrue(stats.frames > 0 && stats.displayed > 0)
            assertTrue("watch-v1" in host.state.value.guestCapabilities)
            checkConsoleBytes(checkNotNull(host.activeFiles))
            roundTrip(checkNotNull(host.activeFiles))
            assertTrue(host.performance.snapshot().separateFiles)
            checkScreenOffDebian(host, ::shell)
            secondTerminal()
            shutdown()

            compose.waitForIdle()
            if (compose.onAllNodesWithContentDescription("返回工作区").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithContentDescription("返回工作区").performClick()
            }
            boot(shortcut = "文本编辑")
            assertEquals(PowerState(attached = true), host.power.state.value)
            compose.waitUntil(20000) {
                compose.onAllNodesWithContentDescription("桌面输入").fetchSemanticsNodes().isNotEmpty()
            }
            await("home shortcut opens Mousepad", 220000, 1000) {
                compose.mainClock.advanceTimeBy(240)
                compose.runOnUiThread { host.requestWindows() }
                host.windows.value.any { it.program.equals("Mousepad", true) && it.active }
            }
            Log.i("CordiCheck", "Home shortcut started Debian and opened Mousepad")
            // The marker is absent from this command and from the new PTY's
            // history. /tmp is a fresh tmpfs, while HOME is on the same ext4.
            shell("test ! -e /tmp/first-boot && cat ~/persistent.txt", Regex.fromLiteral(marker))
            shutdown()
            assertTrue(host.state.value.software)
            compose.runOnUiThread { host.deleteDisk() }
            await("test volume removal", 15000) { !host.state.value.deleting }
            assertNull(host.state.value.error)
            assertEquals(0, host.state.value.softwareCapacity)
            assertEquals(0, store.diskCapacity())
        } catch (failure: Throwable) {
            captureDiagnostic("software-debug.png")
            throw failure
        }
    }

    private fun boot(shortcut: String? = null) {
        val run = host.state.value.runId
        assertEquals(Backend.SOFTWARE, host.state.value.selection)
        compose.onNodeWithText(shortcut ?: "启动到终端").performScrollTo().performClick()
        assertEquals(run + 1, host.state.value.runId)
        if (run == 0L) {
            await("initial image progress", 90000) { (host.state.value.installPercent ?: 0) in 20..99 }
            compose.mainClock.advanceTimeBy(160)
            compose.onNodeWithText("部署 Debian", substring = true).assertIsDisplayed()
            captureRenderedScreen("software-progress.png")
        }
        await("Debian boot", 625000) { host.state.value.phase == Phase.ACTIVE }
        val state = host.state.value
        assertEquals(Backend.SOFTWARE, state.backend)
        assertNull(state.fallback)
        assertTrue(state.workstation)
        assertFalse(state.online)
        assertEquals(4, store.diskCapacity())
        await("initial PTY", 60000) { host.terminal.after(0L) != null }
        Log.i("CordiCheck", "APK boot ${state.runId} ready, ${state.processorCount} vCPUs")
        Log.i("CordiCheck", "Boot ${state.runId} ${host.performance.snapshot()}")
    }

    private fun shutdown() {
        compose.runOnUiThread { host.stop() }
        await("normal guest shutdown", 90000) { host.state.value.phase == Phase.IDLE }
        assertEquals(PowerState(), host.power.state.value)
        assertEquals(4, store.diskCapacity())
        assertEquals(4, host.state.value.softwareCapacity)
    }

    private fun shell(command: String, expected: Regex) {
        val history = host.terminal
        var cursor = 0L
        while (true) cursor = history.after(cursor)?.first ?: break
        compose.runOnUiThread { host.keys("$command\r", history) }
        var output = ""
        try {
            await("PTY output $expected", 60000) {
                history.after(cursor)?.let {
                    cursor = it.first
                    output = (output + String(it.second)).takeLast(8192)
                }
                expected.containsMatchIn(output)
            }
        } catch (failure: AssertionError) {
            throw AssertionError("${failure.message}\n${output.takeLast(800)}", failure)
        }
        Log.i("CordiCheck", "Software PTY confirmed ${expected.find(output)?.value}")
    }

    private fun terminalEvidence() {
        shell("clear\rcat /etc/debian_version\runame -srm\rid\rnproc\rtty\rstty size\rls\rpython3 --version",
            Regex("""Python 3\."""))
        val root = compose.activity.window.decorView
        val rendered = AtomicReference("false")
        compose.waitUntil(30000) {
            compose.runOnUiThread {
                webView(root)?.evaluateJavascript(
                    "root.clientHeight > 100 && document.body.innerText.includes('Python 3.') && " +
                        "document.body.innerText.includes('aarch64')", rendered::set
                )
            }
            rendered.get() == "true"
        }
        captureRenderedScreen("software-terminal.png")
    }

    private fun desktopEvidence() {
        compose.onNodeWithContentDescription("图形桌面").performClick()
        compose.waitForIdle()
        await("XTerm and initial desktop frame", 180000, 1200) {
            if (host.desktop.value != null && host.windows.value.any { it.program.equals("XTerm", true) }) true
            else {
                compose.runOnUiThread {
                    if (host.desktop.value == null) host.requestFrame(true)
                    host.requestWindows()
                }
                false
            }
        }
        val previous = checkNotNull(host.desktop.value)
        compose.onNodeWithText("文件").performClick()
        await("Thunar window", 150000, 1000) {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any { it.program.contains("thunar", true) && it.active }
        }
        await("painted file manager", 90000, 1500) {
            val frame = host.desktop.value
            if (frame != null && frame !== previous && visibleFolders(frame.snapshot())) true
            else {
                compose.runOnUiThread { host.requestFrame(true) }
                false
            }
        }
        compose.mainClock.advanceTimeBy(3800)
        compose.waitForIdle()
        compose.onNodeWithText("正在打开文件", substring = true).assertDoesNotExist()
        val frame = checkNotNull(host.desktop.value)
        captureRenderedScreen("software-device.png", ::visibleFolders)
        context.openFileOutput("software-desktop.png", Context.MODE_PRIVATE).use {
            assertTrue(frame.snapshot().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        Log.i("CordiCheck", "Software desktop ${frame.width}x${frame.height} ${host.windows.value.map { it.program }}")
    }

    private fun secondTerminal() {
        compose.onNodeWithContentDescription("返回终端").performClick()
        compose.onNodeWithContentDescription("新建终端").performClick()
        compose.waitUntil(30000) { host.tabs.value.selectedId == 2 }
        val root = compose.activity.window.decorView
        val active = AtomicReference("false")
        fun waitForPage(expression: String) {
            active.set("false")
            compose.waitUntil(45000) {
                compose.runOnUiThread { webView(root)?.evaluateJavascript(expression, active::set) }
                active.get() == "true"
            }
        }
        waitForPage("typeof window.focusInput === 'function' && document.body.innerText.includes('cordi@')")
        compose.onNodeWithContentDescription("显示键盘").performClick()
        // DOM focus is established before Android finishes starting the
        // input connection. Sending a hardware key during that transition
        // can lose the first character of the fixture's first command.
        compose.waitUntil(30000) {
            compose.runOnUiThread {
                val view = webView(root)
                view != null && view.isFocused && view.hasWindowFocus() &&
                    context.getSystemService(InputMethodManager::class.java).isActive(view) &&
                    ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
        waitForPage("document.hasFocus() && document.activeElement === term.textarea && !pendingResize")
        test.waitForIdleSync()
        val activeTab = host.terminal
        var cursor = 0L
        while (true) cursor = activeTab.after(cursor)?.first ?: break
        for (command in listOf("uname -srm", "tty", "ls -1", "df -h /")) {
            test.sendStringSync(command)
            test.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        }
        var received = ""
        await("keyboard command output on second tab", 30000) {
            activeTab.after(cursor)?.let { (next, bytes) ->
                cursor = next
                received += String(bytes)
            }
            listOf("aarch64", "/dev/pts/", "Pictures", "/dev/vda").all { it in received }
        }
        waitForPage("document.body.innerText.includes('/dev/vda')")
        captureRenderedScreen("software-tabs.png")
        Log.i("CordiCheck", "Repeated keyboard input on a second software PTY with XTerm and Thunar running passed")
    }

    private fun await(label: String, timeout: Long, interval: Long = 200, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        var nextLog = SystemClock.elapsedRealtime() + 30000
        do {
            if (ready()) return
            val state = host.state.value
            if (state.phase == Phase.FAILED) break
            if (SystemClock.elapsedRealtime() >= nextLog) {
                Log.i("CordiCheck", "Waiting for $label, ${state.phase} ${state.progress} ${state.desktopError}")
                nextLog += 30000
            }
            SystemClock.sleep(interval)
        } while (SystemClock.elapsedRealtime() < deadline)
        val state = host.state.value
        fail("Missing $label, ${state.phase} ${state.progress} ${state.error} ${state.desktopError} " +
            "${host.windows.value.map { it.program }}\n${state.diagnostic}")
    }
}
