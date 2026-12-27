package io.github.cordihost.host

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import java.util.concurrent.atomic.AtomicLong

/**
 * The base texture and published tiles are never mutated or recycled. Android
 * can still be rendering a previous frame after the next one has arrived.
 * A frame is self contained, so the UI can skip intermediate presentations
 * without losing any of the patches applied by the decoder.
 */
internal class DesktopFrame private constructor(
    private val base: Bitmap,
    private val tiles: Array<Tile?>,
    val copiedPixels: Int,
    val decodeStarted: Long,
    private val updates: List<Update> = emptyList(),
    private val pendingPixels: Int = 0,
    private val mergedUpdate: Update? = null
) {
    val revision = revisions.incrementAndGet()
    val width = base.width
    val height = base.height
    private val columns = TileGrid.count(width)
    internal val tileCount get() = tiles.count { it != null }

    private class Update(val parents: LongArray, val x: Int, val y: Int, val pixels: Bitmap) {
        val area get() = pixels.width * pixels.height
        fun coveredBy(left: Int, top: Int, image: Bitmap) =
            left <= x && top <= y && left + image.width >= x + pixels.width &&
                top + image.height >= y + pixels.height
    }
    private class Tile(val clip: Rect, val x: Int, val y: Int, val pixels: Bitmap)

    /** The caller supplies the viewport transform. The 1 px apron lets the GPU
     * filter adjacent tiles at fractional scales without sampling a seam. */
    fun draw(canvas: Canvas, paint: Paint?) {
        canvas.drawBitmap(base, 0f, 0f, paint)
        for (tile in tiles) {
            if (tile == null) continue
            canvas.withClip(tile.clip) {
                drawBitmap(tile.pixels, tile.x.toFloat(), tile.y.toFloat(), paint)
            }
        }
        for (part in updates) {
            canvas.drawBitmap(part.pixels, part.x.toFloat(), part.y.toFloat(), paint)
        }
    }

    /** Transfer ownership of one opaque, decoded patch to a persistent
     * texture. Keep a bounded replay list for skipped presentations, surface
     * loss and an immediate switch to Canvas. Never link to a parent frame. */
    fun append(left: Int, top: Int, image: Bitmap, started: Long = System.nanoTime()): DesktopFrame {
        require(left in 0 until width && top in 0 until height &&
            image.width <= width - left && image.height <= height - top)
        if (image.hasAlpha() || image.config != Bitmap.Config.ARGB_8888) {
            return patch(left, top, image, started)
        }
        // Blinking cursors, scrolling panes and video often replace the
        // previous rectangle entirely. Drop the obsolete pixels and remember
        // a few revision numbers so a delayed renderer can still catch up.
        val prior = updates.lastOrNull()?.takeIf { it.coveredBy(left, top, image) }
        val area = image.width * image.height
        if (area * 2 >= width * height) return merge(left, top, image, started)
        image.density = Bitmap.DENSITY_NONE
        val parents = if (prior == null) longArrayOf(revision) else {
            val n = minOf(7, prior.parents.size)
            LongArray(n + 1).also { ids ->
                ids[0] = revision
                prior.parents.copyInto(ids, 1, 0, n)
            }
        }
        val update = Update(parents, left, top, image)
        val pending = pendingPixels - (prior?.area ?: 0) + area
        if ((prior == null && updates.size >= MAX_UPDATES) || pending * 2 >= width * height) {
            // Compact the CPU snapshot without invalidating a current GPU
            // texture. Only this frame keeps the final opaque patch, already
            // included in its base. It replaces the entire pending list.
            return merge(left, top, image, started, update)
        }
        val retained = if (prior == null) updates else updates.dropLast(1)
        return DesktopFrame(base, tiles, 0, started, retained + update, pending)
    }

    /** Return true for a texture rebuild. A GL context only retains a
     * revision number. A missing ancestor requires the whole current image. */
    fun uploadSince(previous: Long?, upload: (Int, Int, Bitmap) -> Unit): Boolean {
        if (previous == revision) return false
        if (previous != null && mergedUpdate != null && previous in mergedUpdate.parents) {
            upload(mergedUpdate.x, mergedUpdate.y, mergedUpdate.pixels)
            return false
        }
        val first = if (previous == null) -1 else updates.indexOfLast { previous in it.parents }
        if (first == -1) {
            upload(0, 0, base)
            for (tile in tiles) if (tile != null) upload(tile.x, tile.y, tile.pixels)
        }
        for (index in first.coerceAtLeast(0) until updates.size) {
            val part = updates[index]
            upload(part.x, part.y, part.pixels)
        }
        return first == -1
    }

    private fun merge(left: Int, top: Int, image: Bitmap, started: Long, update: Update? = null): DesktopFrame {
        image.density = Bitmap.DENSITY_NONE
        val merged = bitmap(width, height)
        val canvas = Canvas(merged)
        draw(canvas, null)
        canvas.drawBitmap(image, left.toFloat(), top.toFloat(), null)
        return DesktopFrame(merged, arrayOfNulls(tiles.size), width * height, started, mergedUpdate = update)
    }

    fun patch(left: Int, top: Int, image: Bitmap, started: Long = System.nanoTime()): DesktopFrame {
        require(left in 0 until width && top in 0 until height &&
            image.width <= width - left && image.height <= height - top)
        image.density = Bitmap.DENSITY_NONE
        val area = image.width * image.height
        // For a large repaint a single blit is cheaper than creating dozens
        // of new textures. Never keep a chain of old frames or patch images.
        if (updates.isNotEmpty() || area * 2 >= width * height) return merge(left, top, image, started)
        val next = tiles.copyOf()
        var copied = 0
        TileGrid.forPatch(width, height, left, top, image.width, image.height) { col, row ->
            val slot = row * columns + col
            val prior = tiles[slot]
            val x = col * TileGrid.SIZE
            val y = row * TileGrid.SIZE
            val clip = prior?.clip ?: Rect(x, y, minOf(x + TileGrid.SIZE, width), minOf(y + TileGrid.SIZE, height))
            val originX = maxOf(x - 1, 0)
            val originY = maxOf(y - 1, 0)
            val w = minOf(clip.right + 1, width) - originX
            val h = minOf(clip.bottom + 1, height) - originY
            val part = bitmap(w, h)
            copied += w * h
            val canvas = Canvas(part)
            if (prior != null) canvas.drawBitmap(prior.pixels, 0f, 0f, null)
            else canvas.drawBitmap(base, -originX.toFloat(), -originY.toFloat(), null)
            canvas.drawBitmap(image, (left - originX).toFloat(), (top - originY).toFloat(), null)
            next[slot] = Tile(clip, originX, originY, part)
        }
        return DesktopFrame(base, next, copied, started)
    }

    companion object {
        private const val MAX_UPDATES = 64
        private val revisions = AtomicLong()
        private fun bitmap(w: Int, h: Int) = createBitmap(w, h)
            .apply { density = Bitmap.DENSITY_NONE }

        fun full(image: Bitmap, started: Long = System.nanoTime()): DesktopFrame {
            image.density = Bitmap.DENSITY_NONE
            return DesktopFrame(image, arrayOfNulls(TileGrid.count(image.width) * TileGrid.count(image.height)),
                0, started)
        }
    }
}

internal object TileGrid {
    const val SIZE = 128
    fun count(length: Int) = (length + SIZE - 1) / SIZE

    inline fun forPatch(width: Int, height: Int, x: Int, y: Int, w: Int, h: Int, visit: (Int, Int) -> Unit) {
        // Include the neighbouring tile whenever its filter apron changes.
        val endX = minOf(x + w, width - 1) / SIZE
        val endY = minOf(y + h, height - 1) / SIZE
        for (row in maxOf(y - 1, 0) / SIZE..endY) {
            for (col in maxOf(x - 1, 0) / SIZE..endX) visit(col, row)
        }
    }
}
