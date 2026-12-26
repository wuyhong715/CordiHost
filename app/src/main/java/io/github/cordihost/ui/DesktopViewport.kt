package io.github.cordihost.ui

import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class Pixel(val x: Int, val y: Int)

/** One transform for drawing, touchscreen gestures, mouse input and the trackpad.
 * Coordinates in the letterbox are ignored, except to finish an ongoing drag. */
internal class DesktopViewport {
    private var areaWidth = 0
    private var areaHeight = 0
    var width = 0
        private set
    var height = 0
        private set
    var zoom = 1f
        private set
    private var panX = 0f
    private var panY = 0f
    val scale get() = if (width == 0 || height == 0) 0f
        else minOf(areaWidth.toFloat() / width, areaHeight.toFloat() / height) * zoom
    val left get() = (areaWidth - width * scale) / 2f + panX
    val top get() = (areaHeight - height * scale) / 2f + panY

    fun layout(viewWidth: Int, viewHeight: Int, imageWidth: Int, imageHeight: Int) {
        if (width != imageWidth || height != imageHeight) fit()
        areaWidth = viewWidth
        areaHeight = viewHeight
        width = imageWidth
        height = imageHeight
        constrain()
    }

    fun fit() {
        zoom = 1f
        panX = 0f
        panY = 0f
    }

    private fun constrain() {
        val dx = ((width * scale - areaWidth) / 2f).coerceAtLeast(0f)
        val dy = ((height * scale - areaHeight) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-dx, dx)
        panY = panY.coerceIn(-dy, dy)
    }

    fun transform(x: Float, y: Float, dx: Float, dy: Float, factor: Float) {
        if (scale <= 0 || factor <= 0 || !factor.isFinite() || !x.isFinite() || !y.isFinite() ||
            !dx.isFinite() || !dy.isFinite()) return
        val next = (zoom * factor).coerceIn(1f, 5f)
        panX += dx + (x - areaWidth / 2f - panX) * (1 - next / zoom)
        panY += dy + (y - areaHeight / 2f - panY) * (1 - next / zoom)
        zoom = next
        constrain()
    }

    fun point(x: Float, y: Float, clamp: Boolean = false): Pixel? {
        if (scale <= 0 || !x.isFinite() || !y.isFinite()) return null
        val px = (x - left) / scale
        val py = (y - top) / scale
        if (!clamp && (px < 0 || py < 0 || px >= width || py >= height)) return null
        return Pixel(px.roundToInt().coerceIn(0, width - 1), py.roundToInt().coerceIn(0, height - 1))
    }

    /** Keep two quick fingertip taps on the same small GTK target. Avoid
     * snapping adjacent buttons when the desktop is scaled down. */
    fun secondTap(first: Pixel, next: Pixel, tolerance: Float): Pixel {
        val distance = hypot((first.x - next.x).toFloat(), (first.y - next.y).toFloat())
        return if (distance <= 16f && distance * scale <= tolerance) first else next
    }

    fun reveal(x: Float, y: Float) {
        if (scale <= 0) return
        val px = x * scale + left
        val py = y * scale + top
        panX += px.coerceIn(areaWidth * .07f, areaWidth * .93f) - px
        panY += py.coerceIn(areaHeight * .07f, areaHeight * .93f) - py
        constrain()
    }
}
