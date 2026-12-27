package io.github.cordihost

import android.app.KeyguardManager
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.AwakeTime
import io.github.cordihost.host.HostController
import io.github.cordihost.host.Phase
import io.github.cordihost.host.PowerState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*

/** Screen control is opt-in for the two disposable, unlocked CI devices. */
internal class TestScreen {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext
    private val power get() = context.getSystemService(PowerManager::class.java)
    val interactive get() = power.isInteractive

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    fun held() = shell("dumpsys power").lineSequence().any {
        it.contains("PARTIAL_WAKE_LOCK") && it.contains("CordiHost:LinuxSession")
    }

    fun withDisplayOff(checks: () -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("cordiScreenTest") == "true")
        assertFalse(context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        fun awaitScreen(on: Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (interactive != on) {
                assertTrue("display interactive=$on", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(150)
            }
        }
        try {
            shell("input keyevent KEYCODE_SLEEP")
            awaitScreen(false)
            assertTrue("no partial wake lock with screen off", held())
            checks()
            assertFalse(interactive)
        } finally {
            shell("input keyevent KEYCODE_WAKEUP")
            shell("wm dismiss-keyguard")
            awaitScreen(true)
        }
    }
}

/** No clock substitution. The optional soak runs for a real half-hour on
 * Android, with the ARM guest writing heartbeats to its existing PTY. */
internal fun checkScreenOffDebian(host: HostController, shell: (String, Regex) -> Unit) {
    val args = InstrumentationRegistry.getArguments()
    if (args.getString("cordiScreenTest") != "true") return
    val soak = args.getString("cordiSoak") == "true"
    val test = InstrumentationRegistry.getInstrumentation()
    val screen = TestScreen()
    val history = host.terminal
    val session = host.state.value.runId
    val period = if (soak) 10 else 1
    shell("for i in {0..400}; do echo CordiTick:\$i/; sleep $period; done & " +
        "echo \$! >/tmp/cordi-clock-pid", Regex("CordiTick:0/"))
    test.runOnMainSync { host.awakeFor(AwakeTime.HALF_HOUR) }
    val deadline = host.power.state.value.until
    val start = deadline - AwakeTime.HALF_HOUR.millis
    assertTrue(start > 0)
    val times = JSONArray()
    val report = JSONObject().put("soak", soak).put("tickPeriodSeconds", period)
        .put("timerMs", deadline - start).put("tickArrivalMsFromScreenOff", times)
    screen.withDisplayOff {
        val off = SystemClock.elapsedRealtime()
        val end = if (soak) deadline else off + 6500L
        var cursor = 0L
        while (true) cursor = history.after(cursor)?.first ?: break
        val ticks = Regex("CordiTick:([0-9]+)/")
        var pending = ""
        var last = off
        var sequence: Int? = null
        // Let onPause withdraw any outstanding request before counting.
        SystemClock.sleep(500)
        val requests = host.performance.snapshot().requests
        while (SystemClock.elapsedRealtime() < end) {
            val now = SystemClock.elapsedRealtime()
            assertFalse(screen.interactive)
            assertEquals(Phase.ACTIVE, host.state.value.phase)
            assertEquals(session, host.state.value.runId)
            if (now < deadline - 1000) assertEquals(deadline, host.power.state.value.until)
            history.after(cursor)?.let { (next, bytes) ->
                cursor = next
                pending += String(bytes)
                var consumed = 0
                for (tick in ticks.findAll(pending)) {
                    val n = tick.groupValues[1].toInt()
                    sequence?.let { assertEquals(it + 1, n) }
                    sequence = n
                    times.put(now - off)
                    last = now
                    consumed = tick.range.last + 1
                }
                pending = pending.substring(consumed).takeLast(80)
            }
            assertTrue("Debian heartbeat stopped", now - last < 45_000)
            SystemClock.sleep(if (soak) 1000 else 150)
        }
        assertTrue("Insufficient screen-off heartbeats", times.length() >= if (soak) 150 else 3)
        if (soak) {
            while (host.power.state.value.awake && SystemClock.elapsedRealtime() < deadline + 15_000) {
                SystemClock.sleep(100)
            }
            assertEquals(PowerState(attached = true), host.power.state.value)
            assertFalse(screen.held())
            report.put("observedReleaseAfterMs", SystemClock.elapsedRealtime() - start)
        } else {
            assertTrue(screen.held())
            assertEquals(deadline, host.power.state.value.until)
        }
        assertEquals(requests, host.performance.snapshot().requests)
        report.put("screenOffMs", SystemClock.elapsedRealtime() - off)
            .put("ticks", times.length()).put("desktopRequestsWhileHidden", 0)
            .put("lockAtStart", true).put("lockAtEnd", !soak)
    }
    assertEquals(session, host.state.value.runId)
    shell("kill \"$(cat /tmp/cordi-clock-pid)\"; echo AFTER-''WAKE", Regex("AFTER-WAKE"))
    report.put("sameSessionRespondedAfterWake", true)
    test.targetContext.openFileOutput("software-power.json", Context.MODE_PRIVATE).bufferedWriter().use {
        it.write(report.toString(2))
    }
    Log.i("CordiCheck", "Screen-off Debian, ${times.length()} ticks, full timer=$soak")
}
