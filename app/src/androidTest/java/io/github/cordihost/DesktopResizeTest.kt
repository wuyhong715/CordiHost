package io.github.cordihost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.DesktopFrame
import io.github.cordihost.host.HostApplication
import io.github.cordihost.ui.DesktopSurface
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Resize the actual SurfaceView without any Linux damage or redraw loop.
 * A missed final resize used to leave only a strip after closing the IME. */
class DesktopResizeTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)

    private fun background(): DesktopFrame {
        val bitmap = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        bitmap.setHasAlpha(false)
        bitmap.density = Bitmap.DENSITY_NONE
        val canvas = Canvas(bitmap)
        val paint = Paint()
        for (i in colors.indices) {
            val x = (i % 2) * 120f
            val y = (i / 2) * 80f
            paint.color = colors[i]
            canvas.drawRect(x, y, x + 120, y + 80, paint)
        }
        return DesktopFrame.full(bitmap)
    }

    private fun matches(screen: Bitmap, origin: IntArray, height: Int): Boolean {
        val width = height * 3 / 2
        val dx = (600 - width) / 2
        fun check(x: Int, y: Int, expected: Int): Boolean {
            val actual = screen.getPixel(origin[0] + x, origin[1] + y)
            return abs(Color.red(actual) - Color.red(expected)) < 12 &&
                abs(Color.green(actual) - Color.green(expected)) < 12 &&
                abs(Color.blue(actual) - Color.blue(expected)) < 12
        }
        for (i in colors.indices) {
            val x = dx + if (i % 2 == 0) 6 else width - 7
            val y = if (i < 2) 6 else height - 7
            if (!check(x, y, colors[i])) return false
        }
        val border = Color.rgb(12, 17, 20)
        return dx == 0 || (check(5, height / 2, border) && check(594, height / 2, border))
    }

    @Test fun stationaryDesktopSurvivesRepeatedWindowResizes() {
        val app = test.targetContext.applicationContext as HostApplication
        val host = app.controller
        val meter = host.performance
        val initial = meter.snapshot().texture
        val sizes = intArrayOf(400, 100, 400, 144, 400, 80, 400, 180, 400)
        val rows = JSONArray()
        val frame = background()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var parent: FrameLayout
            lateinit var desktop: DesktopSurface
            activity.onActivity {
                parent = FrameLayout(it)
                it.setContentView(parent)
                desktop = DesktopSurface(it, host)
                desktop.accelerate(true)
                desktop.show(frame, workstation = true, trackpad = false)
            }
            for ((index, height) in sizes.withIndex()) {
                val prior = meter.snapshot().texture
                activity.onActivity {
                    val params = FrameLayout.LayoutParams(600, height, Gravity.CENTER)
                    if (index == 0) parent.addView(desktop, params) else desktop.layoutParams = params
                }
                val deadline = SystemClock.elapsedRealtime() + 10_000
                val origin = IntArray(2)
                var rendered = false
                while (SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(80)
                    val current = meter.snapshot().texture
                    assertFalse("GLES fallback during resize", current.graphics.fallback)
                    if (!current.graphics.active || current.swaps <= prior.swaps) continue
                    var ready = false
                    test.runOnMainSync {
                        ready = desktop.width == 600 && desktop.height == height && !desktop.isLayoutRequested
                        desktop.getLocationOnScreen(origin)
                    }
                    if (!ready) continue
                    val screen = test.uiAutomation.takeScreenshot() ?: continue
                    try {
                        rendered = matches(screen, origin, height)
                    } finally {
                        screen.recycle()
                    }
                    if (rendered) break
                }
                if (!rendered) captureDiagnostic("desktop-resize-debug.png")
                assertTrue("Missing desktop edges at 600 x $height, step $index", rendered)
                val stats = meter.snapshot().texture
                assertEquals(1L, stats.uploads - initial.uploads)
                assertEquals(1L, stats.rebuilds - initial.rebuilds)
                rows.put(JSONObject().put("height", height).put("edgesMatch", rendered)
                    .put("swaps", stats.swaps - initial.swaps).put("uploads", stats.uploads - initial.uploads))
            }
            val result = JSONObject().put("width", 600).put("driver", meter.graphics.value.driver).put("steps", rows)
            test.targetContext.openFileOutput("resize.json", Context.MODE_PRIVATE).bufferedWriter().use {
                it.write(result.toString(2))
            }
            Log.i("CordiCheck", "GLES window resize: 8 resizes, one texture upload, all edges verified")
        }
    }
}
