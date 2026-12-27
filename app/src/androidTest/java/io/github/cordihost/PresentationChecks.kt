package io.github.cordihost

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.HostController
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*

/** Compare both presentation paths in the very same live Debian session.
 * No minimum fps or timing ratio is assumed on an emulated GPU. */
internal fun checkPresentation(
    compose: AndroidComposeTestRule<*, MainActivity>, host: HostController,
    shell: (String, String) -> Unit
) {
    val test = InstrumentationRegistry.getInstrumentation()
    val payload = test.context.assets.open("presentation-fixture.py").use {
        Base64.getEncoder().encodeToString(it.readBytes())
    }
    shell("echo '$payload' | base64 -d >/tmp/paint.py && echo PAINT-''READY", "PAINT-READY")
    val results = JSONArray()
    val scrollResults = JSONArray()
    val meter = host.performance
    val run = host.state.value.runId
    fun pump(ms: Long) {
        // Desktop polling runs on the Compose test clock. Advance it on
        // every round, including Canvas, at the same cadence.
        val end = SystemClock.elapsedRealtime() + ms
        do {
            compose.mainClock.advanceTimeBy(48L)
            SystemClock.sleep(40L)
        } while (SystemClock.elapsedRealtime() < end)
    }
    // Only the isolated CI device records a system trace. No trace setup
    // or log trigger is present in the installed application.
    if (Build.VERSION.SDK_INT >= 29 && InstrumentationRegistry.getArguments().getString("cordiTrace") == "true") {
        Log.i("CordiCheck", "BeginPresentationTrace")
        compose.waitUntil(15_000) { Trace.isEnabled() }
    }
    // Both paths have already rendered the same Thunar window. Use the
    // same order for the small patch and the scrolling text workload.
    val order = listOf(true, false, false, true)
    for ((index, gl) in (order + order).withIndex()) {
        val scrolling = index >= order.size
        val round = index % order.size + 1
        val series = if (scrolling) "CordiHost.Scroll" else "CordiHost"
        compose.runOnUiThread { host.preferGles(gl) }
        compose.waitUntil(15_000) { meter.graphics.value.active == gl }
        val path = "/tmp/paint-$index"
        shell("python3 /tmp/paint.py $index >$path.log 2>&1 & " +
            "for i in {1..25}; do test -e $path-ready && break; sleep .2; done; " +
            "test -e $path-ready && echo READY-''$index", "READY-$index")
        pump(1200L)
        val before = meter.snapshot()
        val mode = if (gl) "GLES" else "Canvas"
        val time = SystemClock.elapsedRealtimeNanos()
        val cpu = Process.getElapsedCpuTime()
        Trace.beginSection("$series.$mode.$round")
        try {
            compose.runOnUiThread { host.keys("touch $path-go\r") }
            pump(6600L)
        } finally {
            Trace.endSection()
        }
        val endCpu = Process.getElapsedCpuTime()
        val end = SystemClock.elapsedRealtimeNanos()
        val after = meter.snapshot()
        val frames = after.frames - before.frames
        val draws = after.displayed - before.displayed
        val a = before.texture
        val b = after.texture
        assertEquals(gl, b.graphics.active)
        assertTrue(frames > 0 && draws > 0)
        assertEquals(gl, b.swaps > a.swaps)
        assertEquals(run, host.state.value.runId)
        shell("for i in {1..30}; do test -e $path-done && break; sleep .2; done; " +
            "test -e $path-done && echo PAINTED-''$index", "PAINTED-$index")
        // Allow the final damage to arrive even on a slow runner. This is
        // outside the timed section and cannot improve the recorded counts.
        pump(400L)
        // Verify the final emerald block from the Android compositor,
        // including SurfaceView, before destroying the guest window.
        val center = compose.onNodeWithContentDescription("Linux 桌面").fetchSemanticsNode().boundsInWindow.center
        val screenshot = checkNotNull(test.uiAutomation.takeScreenshot())
        val color = screenshot.getPixel(center.x.toInt(), center.y.toInt())
        screenshot.recycle()
        assertTrue("Missing final paint ${color.toUInt().toString(16)}",
            Color.green(color) > 195 && Color.red(color) < 110 && Color.blue(color) in 135..200)
        if (index == order.size) captureDiagnostic("desktop-scroll.png")
        val row = JSONObject().put("round", round).put("path", mode)
            .put("driver", b.graphics.driver).put("x11Edits", if (scrolling) 120 else 60)
            .put("elapsedMs", (end - time) / 1_000_000)
            .put("startElapsedNs", time).put("endElapsedNs", end)
            .put("processCpuMs", endCpu - cpu).put("received", frames).put("draws", draws)
            .put("imageBytes", after.imageBytes - before.imageBytes)
            .put("patches", after.patches - before.patches)
            .put("patchCopyBytes", after.patchBytesWritten - before.patchBytesWritten)
            .put("textureBytes", b.bytes - a.bytes).put("textureFullEquivalentBytes", b.fullBytes - a.fullBytes)
            .put("swaps", b.swaps - a.swaps).put("clipped", b.clipped - a.clipped).put("rebuilds", b.rebuilds - a.rebuilds)
            .put("finalPixel", color.toUInt().toString(16))
        if (scrolling) scrollResults.put(row) else results.put(row)
        Log.i("CordiCheck", "X11 presentation $series $row")
        shell("touch $path-close; until test -e $path-closed; do sleep .2; done; echo CLOSED-''$index", "CLOSED-$index")
    }
    for ((file, rows) in listOf("presentation" to results, "scroll" to scrollResults)) {
        test.targetContext.openFileOutput("$file.json", Context.MODE_PRIVATE).bufferedWriter().use {
            it.write(rows.toString(2))
        }
    }
}
