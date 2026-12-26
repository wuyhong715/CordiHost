package io.github.cordihost

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
            boot()
            shell(". /etc/os-release && test -t 0 && printf '%s/%s %s %s:%s CPUs=%s %s %s\\n' " +
                "\"\$ID\" \"\$VERSION_ID\" \"$(uname -m)\" \"$(id -un)\" \"$(id -u)\" " +
                "\"$(nproc)\" \"$(tty)\" \"$(stty size)\"",
                Regex("""debian/13 aarch64 cordi:1000 CPUs=$cpus /dev/pts/\d+ [1-9]\d* [1-9]\d*"""))
            val marker = UUID.randomUUID().toString()
            shell("echo '$marker' > ~/persistent.txt && touch /tmp/first-boot && sync && echo DISK-''OK",
                Regex("DISK-OK"))
            terminalEvidence()
            desktopEvidence()
            shutdown()

            compose.waitForIdle()
            if (compose.onAllNodesWithContentDescription("返回工作区").fetchSemanticsNodes().isNotEmpty()) {
                compose.onNodeWithContentDescription("返回工作区").performClick()
            }
            boot(desktop = true)
            compose.waitUntil(20000) {
                compose.onAllNodesWithContentDescription("桌面输入").fetchSemanticsNodes().isNotEmpty()
            }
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

    private fun boot(desktop: Boolean = false) {
        val run = host.state.value.runId
        assertEquals(Backend.SOFTWARE, host.state.value.selection)
        compose.onNodeWithText(if (desktop) "启动桌面" else "启动到终端").performScrollTo().performClick()
        assertEquals(run + 1, host.state.value.runId)
        await("Debian boot", 625000) { host.state.value.phase == Phase.ACTIVE }
        val state = host.state.value
        assertEquals(Backend.SOFTWARE, state.backend)
        assertNull(state.fallback)
        assertTrue(state.workstation)
        assertFalse(state.online)
        assertEquals(4, store.diskCapacity())
        await("initial PTY", 60000) { host.terminal.after(0L) != null }
        Log.i("CordiCheck", "APK boot ${state.runId} ready, ${state.processorCount} vCPUs")
    }

    private fun shutdown() {
        compose.runOnUiThread { host.stop() }
        await("normal guest shutdown", 90000) { host.state.value.phase == Phase.IDLE }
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
        val before = sample(previous)
        compose.runOnUiThread { host.launchApp("files") }
        await("Thunar window", 150000, 1000) {
            compose.runOnUiThread { host.requestWindows() }
            host.windows.value.any { it.program.contains("thunar", true) }
        }
        await("painted file manager", 90000, 1500) {
            val frame = host.desktop.value
            if (frame != null && frame !== previous && painted(before, sample(frame))) true
            else {
                compose.runOnUiThread { host.requestFrame(true) }
                false
            }
        }
        val frame = checkNotNull(host.desktop.value)
        compose.waitForIdle()
        captureRenderedScreen("software-device.png")
        context.openFileOutput("software-desktop.png", Context.MODE_PRIVATE).use {
            assertTrue(frame.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        Log.i("CordiCheck", "Software desktop ${frame.width}x${frame.height} ${host.windows.value.map { it.program }}")
    }

    private fun sample(frame: Bitmap): IntArray {
        val sample = Bitmap.createScaledBitmap(frame, 96, 64, true)
        val pixels = IntArray(96 * 64)
        sample.getPixels(pixels, 0, 96, 0, 0, 96, 64)
        sample.recycle()
        return pixels
    }

    // A window appearing in EWMH can precede GTK painting its contents by
    // several seconds. Also require the blue folder icons in our image.
    private fun painted(before: IntArray, after: IntArray): Boolean {
        val changed = after.indices.count { i ->
            kotlin.math.abs(Color.red(after[i]) - Color.red(before[i])) +
                kotlin.math.abs(Color.green(after[i]) - Color.green(before[i])) +
                kotlin.math.abs(Color.blue(after[i]) - Color.blue(before[i])) > 30
        }
        val folders = after.count { Color.blue(it) > 210 && Color.green(it) > 125 &&
            Color.blue(it) - Color.red(it) > 50 }
        return changed > after.size / 30 && folders > 15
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
