package io.github.cordihost.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.opengl.EGL14 as EGL
import android.opengl.EGLConfig
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import io.github.cordihost.host.Graphics
import io.github.cordihost.host.Performance
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/** A separate compositor layer avoids invalidating the whole Compose
 * window on each image. The parent owns input, focus and the local cursor. */
@SuppressLint("ViewConstructor")
internal class DesktopGlView(
    context: Context, private val meter: Performance,
    private val fallback: (DesktopGlView) -> Unit
) : SurfaceView(context), SurfaceHolder.Callback2 {
    private var worker: DisplayThread? = null
    private var scene: DesktopScene? = null
    private var bufferWidth = 0
    private var bufferHeight = 0
    private var generation = 0L

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
    }

    fun show(next: DesktopScene) {
        if (scene == next) return
        scene = next
        submit()
    }

    private fun submit() {
        val frame = scene ?: return
        // The parent gets onSizeChanged before this child is laid out.
        // Wait for the matching SurfaceView geometry before presenting.
        if (frame.width != width || frame.height != height) return
        if (bufferWidth > 0 && bufferHeight > 0) {
            worker?.submit(Draw(frame, bufferWidth, bufferHeight, generation))
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        worker = DisplayThread(holder.surface, meter) { thread, driver ->
            if (worker === thread) {
                if (driver == null) fallback(this)
                else meter.renderer(Graphics(driver, active = true))
            }
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        bufferWidth = width
        bufferHeight = height
        generation++
        submit()
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) = submit()

    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) {
        submit()
        worker?.afterDraw(drawingFinished) ?: drawingFinished.run()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val thread = worker
        worker = null
        bufferWidth = 0
        bufferHeight = 0
        thread?.close()
        val status = meter.graphics.value
        if (status.active) meter.renderer(status.copy(active = false))
    }
}

private data class Draw(val scene: DesktopScene, val width: Int, val height: Int, val generation: Long)

/** A single latest-frame slot. Every snapshot includes enough data to
 * catch the texture up even when input events outpace the display. */
private class DisplayThread(
    private val surface: Surface,
    private val meter: Performance,
    private val ready: (DisplayThread, String?) -> Unit
) {
    private val thread = HandlerThread("CordiDisplay").apply { start() }
    private val queue = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicReference<Draw?>()
    private var window: GlWindow? = null
    private var failed = false

    fun submit(command: Draw) {
        if (pending.getAndSet(command) == null) queue.post {
            val next = pending.getAndSet(null) ?: return@post
            if (failed) return@post
            try {
                val initial = window == null
                val gl = window ?: GlWindow(surface).also {
                    window = it
                    it.open(next.generation)
                }
                val start = System.nanoTime()
                val frame = next.scene.frame
                val upload = gl.draw(next)
                meter.swapped(frame.revision, frame.decodeStarted, upload.rebuilt, upload.calls,
                    upload.pixels, frame.width * frame.height, System.nanoTime() - start, gl.texture.clipped)
                if (initial) main.post { ready(this, gl.texture.driver) }
            } catch (error: RuntimeException) {
                failed = true
                Log.w("CordiDisplay", "GLES unavailable, using Canvas", error)
                main.post { ready(this, null) }
            }
        }
    }

    fun afterDraw(done: Runnable) {
        queue.post(done)
    }

    fun close() {
        // No queued frame backlog or work on the UI thread. SurfaceHolder
        // requires the renderer to stop touching the window before returning.
        pending.set(null)
        val released = CountDownLatch(1)
        queue.post {
            try {
                window?.close()
            } finally {
                released.countDown()
                thread.quitSafely()
            }
        }
        released.await()
    }
}

private const val EGL_BUFFER_AGE_EXT = 0x313D

private class GlWindow(private val surface: Surface) {
    private var display = EGL.EGL_NO_DISPLAY
    private var context = EGL.EGL_NO_CONTEXT
    private var window = EGL.EGL_NO_SURFACE
    private lateinit var config: EGLConfig
    private var generation = 0L
    private var canQueryAge = false
    private val age = IntArray(1)
    lateinit var texture: DesktopTexture
        private set

    fun open(generation: Long) {
        display = EGL.eglGetDisplay(EGL.EGL_DEFAULT_DISPLAY)
        verify(display != EGL.EGL_NO_DISPLAY)
        verify(EGL.eglInitialize(display, IntArray(1), 0, IntArray(1), 0))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL.EGL_RENDERABLE_TYPE, EGL.EGL_OPENGL_ES2_BIT,
            EGL.EGL_SURFACE_TYPE, EGL.EGL_WINDOW_BIT,
            EGL.EGL_RED_SIZE, 8, EGL.EGL_GREEN_SIZE, 8, EGL.EGL_BLUE_SIZE, 8, EGL.EGL_ALPHA_SIZE, 8,
            EGL.EGL_NONE
        )
        verify(EGL.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0)
        config = checkNotNull(configs[0])
        context = EGL.eglCreateContext(display, config, EGL.EGL_NO_CONTEXT,
            intArrayOf(EGL.EGL_CONTEXT_CLIENT_VERSION, 2, EGL.EGL_NONE), 0)
        verify(context != EGL.EGL_NO_CONTEXT)
        bindWindow(generation)
        // KHR_partial_update alone requires declaring the damage via
        // eglSetDamageRegionKHR. Only EXT_buffer_age guarantees retention
        // without that native entry point.
        canQueryAge = EGL.eglQueryString(display, EGL.EGL_EXTENSIONS)
            ?.split(' ')?.contains("EGL_EXT_buffer_age") == true
        texture = DesktopTexture()
    }

    // A resize may leave EGL holding the old, smaller back buffer until
    // the next swap. An idle desktop has no next frame to repair it. Bind
    // a fresh window while keeping the GL context, program and texture.
    private fun bindWindow(generation: Long) {
        if (window != EGL.EGL_NO_SURFACE) {
            verify(EGL.eglMakeCurrent(display, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, EGL.EGL_NO_CONTEXT))
            verify(EGL.eglDestroySurface(display, window))
            window = EGL.EGL_NO_SURFACE
        }
        window = EGL.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL.EGL_NONE), 0)
        verify(window != EGL.EGL_NO_SURFACE)
        verify(EGL.eglMakeCurrent(display, window, window, context))
        this.generation = generation
    }

    fun draw(command: Draw): Upload {
        val resized = command.generation != generation
        if (resized) bindWindow(command.generation)
        val bufferAge = when {
            resized || !canQueryAge -> 0
            EGL.eglQuerySurface(display, window, EGL_BUFFER_AGE_EXT, age, 0) -> age[0]
            else -> {
                canQueryAge = false
                0
            }
        }
        val upload = texture.draw(command.scene, command.width, command.height, bufferAge)
        verify(EGL.eglSwapBuffers(display, window))
        return upload
    }

    private fun verify(ok: Boolean) {
        check(ok) { "EGL error 0x${EGL.eglGetError().toString(16)}" }
    }

    fun close() {
        if (display == EGL.EGL_NO_DISPLAY) return
        EGL.eglMakeCurrent(display, EGL.EGL_NO_SURFACE, EGL.EGL_NO_SURFACE, EGL.EGL_NO_CONTEXT)
        if (window != EGL.EGL_NO_SURFACE) EGL.eglDestroySurface(display, window)
        // All GL objects belong only to this context.
        if (context != EGL.EGL_NO_CONTEXT) EGL.eglDestroyContext(display, context)
        EGL.eglTerminate(display)
        EGL.eglReleaseThread()
    }
}
