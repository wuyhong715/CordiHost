package io.github.cordihost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.DesktopFrame
import kotlin.system.measureNanoTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** On the same Android device compare the previously shipped full-copy
 * compositor to the production compositor. Excludes decode, transport, GPU
 * presentation, input, Linux or VM execution. Timings are observations only. */
class DesktopFrameTest {
    private fun picture(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
            eraseColor(color)
        }

    @Test fun cornersCrossingBoundariesAndOverlapsMatchPixelForPixel() {
        val base = picture(720, 1200, Color.DKGRAY)
        var current = DesktopFrame.full(base)
        val original = current
        val expected = checkNotNull(base.copy(Bitmap.Config.ARGB_8888, true))
        val canvas = Canvas(expected)
        var i = 0
        for ((x, y, w, h) in listOf(
            listOf(0, 0, 3, 1), listOf(127, 127, 2, 2), listOf(128, 256, 13, 7),
            listOf(120, 190, 235, 138), listOf(719, 1199, 1, 1), listOf(0, 0, 620, 888),
            listOf(5, 2, 22, 33), listOf(719, 0, 1, 1200), listOf(0, 1199, 720, 1)
        )) {
            i++
            val patch = picture(w, h, Color.rgb(21 * i, 220 - i, 125))
            val before = current
            current = current.patch(x, y, patch)
            canvas.drawBitmap(patch, x.toFloat(), y.toFloat(), null)
            patch.recycle()
            val actual = current.snapshot()
            assertTrue("Patch $i at $x, $y", actual.sameAs(expected))
            assertNotEquals(before.revision, current.revision)
            assertNotEquals(before.snapshot().getPixel(x, y), actual.getPixel(x, y))
            actual.recycle()
        }
        assertEquals(Color.DKGRAY, original.snapshot().getPixel(0, 0))
        assertThrows(IllegalArgumentException::class.java) {
            current.patch(718, 1199, picture(3, 1, Color.BLACK))
        }
    }

    @Test fun smallEditsHaveBoundedCostAtPhoneAndDesktopResolutions() {
        val results = JSONArray()
        for ((width, height) in listOf(720 to 1200, 1920 to 1080)) {
            val start = picture(width, height, Color.BLACK)
            var tiled = DesktopFrame.full(start)
            var legacy = start
            val oldUs = mutableListOf<Long>()
            val newUs = mutableListOf<Long>()
            var bytes = 0L
            val edits = 48
            val warmup = 8
            repeat(edits + warmup) { i ->
                val patch = picture(12, 24, Color.rgb(25, (i * 17) % 256, 120))
                val x = (i * 37) % (width - patch.width)
                val y = (i * 47) % (height - patch.height)
                fun old() {
                    val before = legacy
                    val ns = measureNanoTime {
                        legacy = checkNotNull(before.copy(Bitmap.Config.ARGB_8888, true))
                        Canvas(legacy).drawBitmap(patch, x.toFloat(), y.toFloat(), null)
                    }
                    if (before !== start) before.recycle()
                    if (i >= warmup) oldUs.add(ns / 1000)
                }
                fun new() {
                    val ns = measureNanoTime { tiled = tiled.patch(x, y, patch) }
                    assertTrue(tiled.copiedPixels in 1..(4 * 130 * 130))
                    if (i >= warmup) {
                        newUs.add(ns / 1000)
                        bytes += tiled.copiedPixels * 4L
                    }
                }
                if (i % 2 == 0) { old(); new() } else { new(); old() }
                patch.recycle()
            }
            val flattened = tiled.snapshot()
            assertTrue("Final frame differs", flattened.sameAs(legacy))
            val fullBytes = width * height * 4L * edits
            assertTrue(bytes < fullBytes / 10)
            fun stats(times: List<Long>) = JSONObject()
                .put("p50Us", times.sorted()[(times.size - 1) / 2])
                .put("p95Us", times.sorted()[(times.size * 95 + 99) / 100 - 1])
                .put("samplesUs", JSONArray(times))
            val result = JSONObject().put("width", width).put("height", height)
                .put("edits", edits).put("warmup", warmup).put("patch", "12x24")
                .put("legacy", stats(oldUs).put("destinationBytes", fullBytes))
                .put("tiled", stats(newUs).put("destinationBytes", bytes))
                .put("pixelsMatch", true)
            results.put(result)
            Log.i("CordiCheck", "Patch benchmark ${width}x$height old=$fullBytes tiled=$bytes bytes")
            flattened.recycle()
            start.recycle()
            legacy.recycle()
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.openFileOutput("tiles.json", Context.MODE_PRIVATE).bufferedWriter().use {
            it.write(results.toString(2))
        }
    }
}
