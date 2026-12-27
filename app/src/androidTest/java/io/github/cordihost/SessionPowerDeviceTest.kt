package io.github.cordihost

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.*
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class SessionPowerDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val test = InstrumentationRegistry.getInstrumentation()
    private val context get() = test.targetContext
    private val host get() = (context.applicationContext as HostApplication).controller
    private val power get() = context.getSystemService(PowerManager::class.java)
    private val notifications get() = context.getSystemService(NotificationManager::class.java)

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        test.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun held() = shell("dumpsys power").lineSequence().any {
        it.contains("PARTIAL_WAKE_LOCK") && it.contains("CordiHost:LinuxSession")
    }

    private fun notification() = notifications.activeNotifications.firstOrNull {
        it.notification.channelId == SessionService.CHANNEL
    }?.notification

    private fun action(title: String) = notification()?.actions?.find { it.title.toString() == title }?.actionIntent

    private fun waitFor(label: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 15_000L
        while (!condition()) {
            assertTrue(label, SystemClock.elapsedRealtime() < until)
            SystemClock.sleep(150)
        }
    }

    @Test fun sleepingScreenKeepsPtyWorkingAndStopReleasesTheLock() {
        // Only turn off the display in the workflow's disposable, unlocked AVD.
        assumeTrue(InstrumentationRegistry.getArguments().getString("cordiScreenTest") == "true")
        assertFalse(context.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        assertTrue(notifications.areNotificationsEnabled())
        val previous = host.state.value.preference
        val evidence = JSONObject()
        val counter = File(context.filesDir, "home/power-${SystemClock.elapsedRealtime()}")
        try {
            compose.runOnUiThread { host.preference(Preference.NATIVE) }
            compose.onNodeWithContentDescription("锁屏运行").performClick()
            compose.onNodeWithText("30 分钟").performScrollTo().performClick()
            compose.onNodeWithText("30 分钟").assertIsSelected()
            assertFalse(host.power.state.value.awake)
            assertFalse(held())
            compose.onNodeWithText("完成").performClick()
            compose.onNodeWithText("打开终端").performClick()
            compose.waitUntil(20_000) { host.state.value.phase == Phase.ACTIVE && host.power.state.value.awake }
            waitFor("foreground notification with countdown") {
                (notification()?.flags ?: 0) and Notification.FLAG_FOREGROUND_SERVICE != 0 &&
                    action("恢复省电") != null && action("停止会话") != null
            }
            val original = host.state.value.runId
            val deadline = host.power.state.value.until
            val release = checkNotNull(action("恢复省电"))
            assertTrue(release.isImmutable)
            assertTrue(held())
            compose.onNodeWithContentDescription("锁屏运行").performClick()
            compose.onNodeWithText("锁屏运行中", substring = true).assertIsDisplayed()
            captureRenderedScreen("power.png")
            compose.onNodeWithText("完成").performClick()
            compose.activityRule.scenario.recreate()
            assertEquals(deadline, host.power.state.value.until)
            compose.runOnUiThread {
                host.keys("for i in $(seq 1 90); do echo x >> ${counter.name}; sleep 1; done\r")
            }
            waitFor("running PTY counter") { counter.length() >= 2 }
            try {
                shell("input keyevent KEYCODE_SLEEP")
                waitFor("display off") { !power.isInteractive }
                assertTrue("no partial wake lock with screen off", held())
                val from = counter.length()
                val start = SystemClock.elapsedRealtime()
                waitFor("three more PTY ticks during screen off") { counter.length() >= from + 6 }
                assertFalse(power.isInteractive)
                assertEquals(Phase.ACTIVE, host.state.value.phase)
                evidence.put("ticksWhileScreenOff", (counter.length() - from) / 2)
                    .put("elapsedMs", SystemClock.elapsedRealtime() - start)
                    .put("partialWakeLockInDumpsys", true)
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
                shell("wm dismiss-keyguard")
                waitFor("wake up") { power.isInteractive }
            }
            assertEquals(original, host.state.value.runId)
            assertEquals(deadline, host.power.state.value.until)
            release.send()
            waitFor("only the wake lock released") {
                !host.power.state.value.awake && action("恢复省电") == null && !held()
            }
            assertEquals(Phase.ACTIVE, host.state.value.phase)
            evidence.put("sameRunAfterWake", true).put("releasedWithoutStop", true)
            val oldStop = checkNotNull(action("停止会话"))
            oldStop.send()
            waitFor("normal shutdown") { !host.state.value.busy && notification() == null }
            assertEquals(PowerState(), host.power.state.value)
            compose.waitUntil(15000) { compose.activity.hasWindowFocus() }
            compose.runOnUiThread { host.start() }
            compose.waitUntil(20_000) { host.state.value.phase == Phase.ACTIVE }
            assertNotEquals(original, host.state.value.runId)
            assertFalse(held())
            compose.runOnUiThread { host.awakeFor(AwakeTime.TWO_HOURS) }
            waitFor("new notification") { action("恢复省电") != null && held() }
            for (old in listOf(release, oldStop)) {
                try {
                    old.send()
                } catch (_: PendingIntent.CanceledException) {
                    // A platform-cancelled action is also safe.
                }
            }
            SystemClock.sleep(750)
            assertEquals(Phase.ACTIVE, host.state.value.phase)
            assertTrue(held())
            checkNotNull(action("停止会话")).send()
            waitFor("second stop and lock cleanup") {
                !host.state.value.busy && !held() && notification() == null
            }
            evidence.put("oneShot", true).put("oldActionsIgnored", true)
                .put("releasedOnStop", true).put("activityRecreated", true)
            context.openFileOutput("power.json", Context.MODE_PRIVATE).bufferedWriter().use {
                it.write(evidence.toString(2))
            }
            Log.i("CordiCheck", "Screen-off PTY and foreground session $evidence")
        } finally {
            compose.runOnUiThread { host.stop() }
            waitFor("clean up power test session") { !host.state.value.busy }
            compose.runOnUiThread {
                host.awakeFor(AwakeTime.NORMAL)
                host.preference(previous)
            }
            counter.delete()
        }
    }
}
