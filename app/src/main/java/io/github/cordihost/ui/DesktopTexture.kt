package io.github.cordihost.ui

import android.opengl.GLES20 as GL
import android.opengl.GLUtils
import io.github.cordihost.host.DesktopFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A snapshot of the input viewport. GL and touch use the same origin
 * and scale, including when the desktop extends beyond the visible area. */
internal data class DesktopScene(
    val frame: DesktopFrame, val left: Float, val top: Float, val scale: Float,
    val width: Int, val height: Int
)

internal data class Upload(val rebuilt: Boolean, val calls: Int, val pixels: Int)

/** Owned by a single EGL context. No bitmap or frame is kept here after
 * drawing. The guest supplies pixels only, never shaders or GL commands. */
internal class DesktopTexture {
    val driver = checkNotNull(GL.glGetString(GL.GL_RENDERER)).filterNot { it.isISOControl() }.take(160)
    private val program = GL.glCreateProgram()
    private val rect: Int
    private val texture: Int
    private val maxSize: Int
    private val corners = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }
    private var width = 0
    private var height = 0
    private var filter = GL.GL_LINEAR
    private var revision: Long? = null
    private val damage = BufferDamage()
    var clipped = false
        private set

    init {
        check(driver.isNotBlank() && program != 0)
        val value = IntArray(1)
        GL.glGetIntegerv(GL.GL_MAX_TEXTURE_SIZE, value, 0)
        maxSize = value[0]
        // The first bitmap row is at texture v=0. The negative quad height
        // places it at the top of the screen, with no CPU flip or rotation.
        attach(GL.GL_VERTEX_SHADER, """
            attribute vec2 corner;
            uniform vec4 rect;
            varying highp vec2 uv;
            void main() {
                gl_Position = vec4(rect.xy + corner * rect.zw, 0.0, 1.0);
                uv = corner;
            }
        """)
        attach(GL.GL_FRAGMENT_SHADER, """
            precision mediump float;
            uniform sampler2D desktop;
            varying highp vec2 uv;
            void main() {
                gl_FragColor = vec4(texture2D(desktop, uv).rgb, 1.0);
            }
        """)
        GL.glBindAttribLocation(program, 0, "corner")
        GL.glLinkProgram(program)
        GL.glGetProgramiv(program, GL.GL_LINK_STATUS, value, 0)
        check(value[0] == GL.GL_TRUE) { "GLES program link failed" }
        GL.glUseProgram(program)
        rect = GL.glGetUniformLocation(program, "rect")
        check(rect >= 0)
        GL.glUniform1i(GL.glGetUniformLocation(program, "desktop"), 0)
        GL.glEnableVertexAttribArray(0)
        GL.glVertexAttribPointer(0, 2, GL.GL_FLOAT, false, 0, corners)
        GL.glGenTextures(1, value, 0)
        texture = value[0]
        GL.glBindTexture(GL.GL_TEXTURE_2D, texture)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, filter)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, filter)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
        GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
        GL.glDisable(GL.GL_DITHER)
        GL.glClearColor(12f / 255f, 17f / 255f, 20f / 255f, 1f)
        checkGl()
    }

    private fun attach(type: Int, source: String) {
        val shader = GL.glCreateShader(type)
        try {
            GL.glShaderSource(shader, source)
            GL.glCompileShader(shader)
            val result = IntArray(1)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, result, 0)
            check(result[0] == GL.GL_TRUE) { "GLES shader compilation failed" }
            GL.glAttachShader(program, shader)
        } finally {
            GL.glDeleteShader(shader)
        }
    }

    fun draw(scene: DesktopScene, bufferWidth: Int, bufferHeight: Int, bufferAge: Int = 0): Upload {
        val frame = scene.frame
        if (width != frame.width || height != frame.height) {
            width = frame.width
            height = frame.height
            check(maxOf(width, height) <= maxSize) { "Insufficient GL texture size" }
            GL.glTexImage2D(GL.GL_TEXTURE_2D, 0, GL.GL_RGBA, width, height, 0,
                GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, null)
            revision = null
        }
        var pixels = 0
        var calls = 0
        var changed: Damage? = null
        val rebuilt = frame.uploadSince(revision) { x, y, bitmap ->
            GLUtils.texSubImage2D(GL.GL_TEXTURE_2D, 0, x, y, bitmap)
            pixels += bitmap.width * bitmap.height
            val patch = Damage(x, y, x + bitmap.width, y + bitmap.height)
            changed = changed?.union(patch) ?: patch
            calls++
        }
        val projection = Projection(scene.left, scene.top, scene.scale,
            scene.width, scene.height, bufferWidth, bufferHeight)
        // At exactly one texel per output pixel, fixed-point filtering can
        // mix a neighbouring texel into sharp text even at its nominal centre.
        val aligned = scene.scale == 1f && scene.width == bufferWidth && scene.height == bufferHeight &&
            scene.left % 1f == 0f && scene.top % 1f == 0f
        val sampling = if (aligned) GL.GL_NEAREST else GL.GL_LINEAR
        if (sampling != filter) {
            filter = sampling
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, filter)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, filter)
        }
        val repair = damage.repair(bufferAge, projection, if (rebuilt) null else changed)
        GL.glViewport(0, 0, bufferWidth, bufferHeight)
        clipped = repair != null && (repair.width < bufferWidth || repair.height < bufferHeight)
        if (repair != null && clipped) {
            GL.glEnable(GL.GL_SCISSOR_TEST)
            GL.glScissor(repair.left, bufferHeight - repair.bottom, repair.width, repair.height)
        } else GL.glDisable(GL.GL_SCISSOR_TEST)
        GL.glClear(GL.GL_COLOR_BUFFER_BIT)
        GL.glUniform4f(rect, 2f * scene.left / scene.width - 1f, 1f - 2f * scene.top / scene.height,
            2f * width * scene.scale / scene.width, -2f * height * scene.scale / scene.height)
        GL.glDrawArrays(GL.GL_TRIANGLE_STRIP, 0, 4)
        checkGl()
        revision = frame.revision
        return Upload(rebuilt, calls, pixels)
    }

    private fun checkGl() {
        val error = GL.glGetError()
        check(error == GL.GL_NO_ERROR) { "GLES error 0x${error.toString(16)}" }
    }
}
