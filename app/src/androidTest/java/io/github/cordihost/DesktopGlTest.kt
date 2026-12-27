package io.github.cordihost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.opengl.EGL14 as EGL
import android.opengl.EGLConfig
import android.opengl.GLES20 as GL
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.host.DesktopFrame
import io.github.cordihost.ui.DesktopScene
import io.github.cordihost.ui.DesktopTexture
import io.github.cordihost.ui.Upload
import java.nio.ByteBuffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A real GLES context, the production shaders and an independent CPU
 * reference. No emulator-specific mocked GL calls or readback in the app. */
class DesktopGlTest {
    private fun image(w: Int, h: Int, color: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
            setHasAlpha(false)
            eraseColor(color)
        }

    private fun context(w: Int, h: Int, block: (DesktopTexture) -> Unit) {
        val display = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY)
        assertTrue(EGL.eglInitialize(display, IntArray(1), 0, IntArray(1), 0))
        var ctx = EGL.EGL_NO_CONTEXT
        var surface = EGL.EGL_NO_SURFACE
        try {
            val configs = arrayOfNulls<EGLConfig>(1)
            val attrs = intArrayOf(EGL.EGL_SURFACE_TYPE, EGL.EGL_PBUFFER_BIT, EGL.EGL_RENDERABLE_TYPE,
                EGL.EGL_OPENGL_ES2_BIT, EGL.EGL_RED_SIZE, 8, EGL.EGL_GREEN_SIZE, 8, EGL.EGL_BLUE_SIZE, 8,
                EGL.EGL_ALPHA_SIZE, 8, EGL.EGL_NONE)
            assertTrue(EGL.eglChooseConfig(display, attrs, 0, configs, 0, 1, IntArray(1), 0))
            val cfg = checkNotNull(configs[0])
            ctx = EGL.eglCreateContext(display, cfg, EGL.EGL_NO_CONTEXT,
                intArrayOf(EGL.EGL_CONTEXT_CLIENT_VERSION, 2, EGL.EGL_NONE), 0)
            surface = EGL.eglCreatePbufferSurface(display, cfg,
                intArrayOf(EGL.EGL_WIDTH, w, EGL.EGL_HEIGHT, h, EGL.EGL_NONE), 0)
            assertTrue(EGL.eglMakeCurrent(display, surface, surface, ctx))
            block(DesktopTexture())
        } finally {
            EGL.eglMakeCurrent(display, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, EGL.EGL_NO_CONTEXT)
            if (surface != EGL.EGL_NO_SURFACE) EGL.eglDestroySurface(display, surface)
            if (ctx != EGL.EGL_NO_CONTEXT) EGL.eglDestroyContext(display, ctx)
            EGL.eglTerminate(display)
            EGL.eglReleaseThread()
        }
    }

    private fun read(w: Int, h: Int): Bitmap {
        val data = ByteBuffer.allocateDirect(w * h * 4)
        GL.glReadPixels(0, 0, w, h, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, data)
        assertEquals(GL.GL_NO_ERROR, GL.glGetError())
        val result = image(w, h, Color.BLACK)
        // RGBA_8888 in both buffers, with rows counted from opposite ends.
        val upright = ByteBuffer.allocate(w * h * 4)
        for (y in h - 1 downTo 0) {
            data.limit((y + 1) * w * 4).position(y * w * 4)
            upright.put(data)
        }
        upright.rewind()
        result.copyPixelsFromBuffer(upright)
        return result
    }

    private fun assertPixels(expected: Bitmap) {
        val actual = read(expected.width, expected.height)
        try {
            val a = IntArray(expected.width)
            val b = IntArray(expected.width)
            for (y in 0 until expected.height) {
                expected.getPixels(a, 0, a.size, 0, y, a.size, 1)
                actual.getPixels(b, 0, b.size, 0, y, b.size, 1)
                if (!a.contentEquals(b)) {
                    val x = a.indices.first { a[it] != b[it] }
                    fail("GLES pixel at $x,$y expected ${a[x].toUInt().toString(16)}, got ${b[x].toUInt().toString(16)}")
                }
            }
        } finally {
            actual.recycle()
        }
    }

    @Test fun realTextureSurvivesSkippedFramesZoomResizeAndContextRecreation() {
        val w = 320
        val h = 256
        val base = image(w, h, Color.DKGRAY)
        var frame = DesktopFrame.full(base)
        val expected = checkNotNull(base.copy(Bitmap.Config.ARGB_8888, true))
        val canvas = Canvas(expected)
        fun patch(x: Int, y: Int, width: Int, height: Int, color: Int) {
            val tile = image(width, height, color)
            frame = frame.append(x, y, tile)
            canvas.drawBitmap(tile, x.toFloat(), y.toFloat(), null)
        }
        fun scene() = DesktopScene(frame, 0f, 0f, 1f, w, h)
        context(w, h) { texture ->
            fun draw(age: Int = 0) = texture.draw(scene(), w, h, age)
            assertEquals(Upload(true, 1, w * h), draw())
            assertFalse(texture.clipped)
            patch(0, 0, 7, 9, Color.GREEN)
            // A pbuffer keeps its previous contents until we overwrite it.
            // Emulate age 1, then restore the original content for age 2.
            assertEquals(Upload(false, 1, 63), draw(1))
            assertTrue(texture.clipped)
            assertPixels(expected)
            GL.glDisable(GL.GL_SCISSOR_TEST)
            GL.glClearColor(68f / 255f, 68f / 255f, 68f / 255f, 1f)
            GL.glClear(GL.GL_COLOR_BUFFER_BIT)
            GL.glClearColor(12f / 255f, 17f / 255f, 20f / 255f, 1f)
            patch(36, 70, 10, 12, Color.RED)
            assertEquals(Upload(false, 1, 120), draw(2))
            assertTrue(texture.clipped)
            assertPixels(expected)
            // Deliberately present only the last of these four frames.
            patch(w - 1, h - 1, 1, 1, Color.BLUE)
            patch(116, 121, 39, 31, Color.RED)
            patch(127, 127, 41, 9, Color.YELLOW)
            patch(0, h - 2, w, 2, Color.CYAN)
            assertEquals(Upload(false, 4, 1 + 39 * 31 + 41 * 9 + w * 2), draw(1))
            assertPixels(expected)
            val scaled = DesktopScene(frame, 16f, 24f, .5f, w, h)
            assertEquals(Upload(false, 0, 0), texture.draw(scaled, w, h, 1))
            assertFalse(texture.clipped)
            val zoom = read(w, h)
            assertEquals(Color.rgb(12, 17, 20), zoom.getPixel(0, 0))
            assertEquals(Color.GREEN, zoom.getPixel(17, 25))
            // At half scale the seventh green texel shares a pixel with
            // the grey background. The sampler must switch back to linear.
            assertTrue(Color.green(zoom.getPixel(19, 25)) in 158..165)
            assertEquals(Color.YELLOW, zoom.getPixel(16 + 72, 24 + 65))
            assertEquals(Color.rgb(12, 17, 20), zoom.getPixel(w - 1, h - 1))
            zoom.recycle()
            assertEquals(Upload(false, 0, 0), draw())
            assertPixels(expected)
        }
        context(w, h) { texture ->
            assertEquals(Upload(true, 7, w * h + 63 + 120 + 1 + 39 * 31 + 41 * 9 + w * 2),
                texture.draw(scene(), w, h))
            assertPixels(expected)
            // Roll over the bounded replay list, then replace most of the screen.
            repeat(75) { patch(5 + it, it, 12, 24, Color.MAGENTA) }
            assertTrue(texture.draw(scene(), w, h).rebuilt)
            assertPixels(expected)
            patch(20, 30, 240, 190, Color.CYAN)
            assertEquals(Upload(true, 1, w * h), texture.draw(scene(), w, h))
            assertPixels(expected)
            assertTrue(expected.sameAs(frame.snapshot().apply { setHasAlpha(false) }))
            val resized = DesktopFrame.full(image(w / 2, h / 2, Color.RED))
            assertEquals(Upload(true, 1, w * h / 4),
                texture.draw(DesktopScene(resized, 0f, 0f, 2f, w, h), w, h))
            assertPixels(image(w, h, Color.RED))
        }
        Log.i("CordiCheck", "GLES pixel match: overlap, skipped frames, zoom, letterbox, resize and EGL recreation")
    }

    @Test fun redundantPatchesAreDroppedAndCanvasFallbackRetainsEveryVisiblePixel() {
        val base = image(320, 256, Color.BLACK)
        val expected = checkNotNull(base.copy(Bitmap.Config.ARGB_8888, true))
        val canvas = Canvas(expected)
        val seed = image(15, 18, Color.CYAN)
        canvas.drawBitmap(seed, 125f, 123f, null)
        // Start with tiles from the Canvas path, then switch to GPU.
        var frame = DesktopFrame.full(base).patch(125, 123, seed)
        val original = frame
        var recentlyDisplayed = frame.revision
        repeat(240) { i ->
            val rect = image(120, 68, Color.rgb(i, 90, 30))
            canvas.drawBitmap(rect, 10f, 30f, null)
            frame = frame.append(10, 30, rect)
            assertEquals(0, frame.copiedPixels)
            if (i == 235) recentlyDisplayed = frame.revision
        }
        var count = 0
        assertFalse(frame.uploadSince(recentlyDisplayed) { x, y, part ->
            count++
            assertEquals(10, x)
            assertEquals(30, y)
            assertEquals(120 * 68, part.width * part.height)
        })
        assertEquals(1, count)
        count = 0
        assertTrue(frame.uploadSince(original.revision) { _, _, _ -> count++ })
        assertEquals(original.tileCount + 2, count) // base, tiles and one surviving edit
        context(320, 256) { texture ->
            texture.draw(DesktopScene(frame, 0f, 0f, 1f, 320, 256), 320, 256)
            assertPixels(expected)
            val alpha = Bitmap.createBitmap(13, 79, Bitmap.Config.ARGB_8888).apply {
                density = Bitmap.DENSITY_NONE
                eraseColor(0x80ff0000.toInt())
            }
            canvas.drawBitmap(alpha, 64f, 70f, null)
            frame = frame.append(64, 70, alpha)
            assertEquals(320 * 256, frame.copiedPixels)
            assertTrue(texture.draw(DesktopScene(frame, 0f, 0f, 1f, 320, 256), 320, 256, 1).rebuilt)
            assertPixels(expected)
            assertTrue(expected.sameAs(frame.snapshot().apply { setHasAlpha(false) }))
        }
        assertEquals(Color.BLACK, original.snapshot().getPixel(40, 40))
    }

    @Test fun compactingTheSnapshotDoesNotReuploadAnUpToDateTexture() {
        val w = 160
        val h = 128
        val expected = image(w, h, Color.BLACK)
        val canvas = Canvas(expected)
        var frame = DesktopFrame.full(image(w, h, Color.BLACK))
        fun scene() = DesktopScene(frame, 0f, 0f, 1f, w, h)
        fun edit(x: Int, y: Int, width: Int, height: Int, color: Int) {
            val part = image(width, height, color)
            canvas.drawBitmap(part, x.toFloat(), y.toFloat(), null)
            frame = frame.append(x, y, part)
        }
        context(w, h) { texture ->
            assertEquals(Upload(true, 1, w * h), texture.draw(scene(), w, h))
            // Like a scrolling text pane, the changed rectangle moves by
            // a few pixels. Every third patch hits the replay area bound.
            repeat(36) { i ->
                edit(5 + i % 5, 12, 80, 48, Color.rgb(i * 7, 90, 130))
                assertEquals(if (i % 3 == 2) w * h else 0, frame.copiedPixels)
                assertEquals(Upload(false, 1, 80 * 48), texture.draw(scene(), w, h, 1))
                assertTrue(texture.clipped)
            }
            assertPixels(expected)
            // An older texture must still recover the skipped changes.
            repeat(3) { i -> edit(60 + i, 30, 80, 48, Color.rgb(30, i * 100, 120)) }
            assertEquals(Upload(true, 1, w * h), texture.draw(scene(), w, h, 1))
            assertPixels(expected)
            // Small edits can hit the count bound before the area bound.
            repeat(65) { i ->
                edit(1 + i, 100, 3, 4, Color.rgb(40, 80, i * 3))
                assertEquals(if (i == 64) w * h else 0, frame.copiedPixels)
                assertEquals(Upload(false, 1, 12), texture.draw(scene(), w, h, 1))
            }
            assertPixels(expected)
            assertTrue(expected.sameAs(frame.snapshot().apply { setHasAlpha(false) }))
        }
        context(w, h) { texture ->
            assertEquals(Upload(true, 1, w * h), texture.draw(scene(), w, h))
            assertPixels(expected)
        }
        Log.i("CordiCheck", "GLES snapshot compaction: 13 incremental uploads, skipped edits and fresh context verified")
    }

    @Test fun subimageVolumeAndOutputAtPhoneAndFullHd() {
        val results = JSONArray()
        for ((w, h) in listOf(720 to 1200, 1920 to 1080)) context(w, h) { texture ->
            val expected = image(w, h, Color.BLACK)
            val canvas = Canvas(expected)
            var frame = DesktopFrame.full(image(w, h, Color.BLACK))
            fun draw() = texture.draw(DesktopScene(frame, 0f, 0f, 1f, w, h), w, h)
            assertTrue(draw().rebuilt)
            var uploaded = 0L
            val samples = JSONArray()
            val start = System.nanoTime()
            repeat(56) { i ->
                val part = image(12, 24, Color.rgb(25, (i * 17) % 256, 120))
                val x = (i * 37) % (w - part.width)
                val y = (i * 47) % (h - part.height)
                canvas.drawBitmap(part, x.toFloat(), y.toFloat(), null)
                val before = System.nanoTime()
                frame = frame.append(x, y, part)
                val upload = draw()
                val micros = (System.nanoTime() - before) / 1000L
                assertEquals(0, frame.copiedPixels)
                assertEquals(Upload(false, 1, 12 * 24), upload)
                if (i >= 8) {
                    samples.put(micros)
                    uploaded += upload.pixels * 4L
                }
            }
            GL.glFinish()
            val total = (System.nanoTime() - start) / 1000000L
            assertPixels(expected)
            val full = w * h * 4L * 48
            assertEquals(48L * 12 * 24 * 4, uploaded)
            results.put(JSONObject().put("width", w).put("height", h).put("driver", texture.driver)
                .put("edits", 48).put("warmup", 8).put("patch", "12x24").put("textureBytes", uploaded)
                .put("fullEquivalentBytes", full).put("appendAndDrawUs", samples)
                .put("includingWarmupAndFinishMs", total).put("pixelsMatch", true))
            Log.i("CordiCheck", "GLES ${texture.driver} ${w}x$h submitted $uploaded bytes, full equivalent $full")
        }
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.openFileOutput("gles.json", Context.MODE_PRIVATE).bufferedWriter().use { it.write(results.toString(2)) }
    }
}
