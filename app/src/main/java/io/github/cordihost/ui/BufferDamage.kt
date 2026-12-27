package io.github.cordihost.ui

import kotlin.math.ceil
import kotlin.math.floor

/** Half-open rectangle, measured from the top left. */
internal data class Damage(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    fun union(other: Damage) = Damage(minOf(left, other.left), minOf(top, other.top),
        maxOf(right, other.right), maxOf(bottom, other.bottom))
}

/** All fields affecting the quad's position, excluding the bitmap itself. */
internal data class Projection(
    val left: Float, val top: Float, val scale: Float,
    val viewWidth: Int, val viewHeight: Int, val bufferWidth: Int, val bufferHeight: Int
) {
    fun project(area: Damage): Damage {
        // Expand in texture space for bilinear filtering, then by one output
        // pixel for floating point rounding. Zoom and pan can push all of a
        // changed rectangle outside the visible buffer.
        val sx = bufferWidth.toDouble() / viewWidth
        val sy = bufferHeight.toDouble() / viewHeight
        return Damage(
            (floor((left + (area.left - 1) * scale) * sx).toInt() - 1).coerceIn(0, bufferWidth),
            (floor((top + (area.top - 1) * scale) * sy).toInt() - 1).coerceIn(0, bufferHeight),
            (ceil((left + (area.right + 1) * scale) * sx).toInt() + 1).coerceIn(0, bufferWidth),
            (ceil((top + (area.bottom + 1) * scale) * sy).toInt() + 1).coerceIn(0, bufferHeight)
        )
    }
}

/** EGL_EXT_buffer_age reports how many swaps ago this particular back
 * buffer was drawn. Age 0 is undefined. A null entry requires a full draw.
 * Store only each frame's change, never the accumulated repair rectangle. */
internal class BufferDamage {
    private var last: Projection? = null
    private val history = arrayOfNulls<Damage>(4)

    fun repair(age: Int, projection: Projection, changed: Damage?): Damage? {
        val change = if (projection == last && changed != null) projection.project(changed) else null
        last = projection
        var result = change
        if (age in 1..history.size + 1) {
            for (i in 0 until age - 1) {
                val past = history[i]
                result = if (past != null) result?.union(past) else null
            }
        } else result = null
        history.copyInto(history, 1, 0, history.lastIndex)
        history[0] = change
        return result
    }
}
