package io.github.cordihost.host

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SessionStats(
    val preparingMs: Long?,
    val bootMs: Long?,
    val desktopMs: Long?,
    val binary: Boolean,
    val separateDisplay: Boolean,
    val separateFiles: Boolean,
    val requests: Long,
    val unchanged: Long,
    val frames: Long,
    val displayed: Long,
    val recentDraws: Int,
    val patches: Long,
    val imageBytes: Long,
    val patchBytesWritten: Long,
    val fullCopyEquivalent: Long,
    val decodeP50Us: Long?,
    val decodeP95Us: Long?,
    val inputSamples: Int,
    val nextDrawP50Ms: Long?,
    val nextDrawP95Ms: Long?,
    val texture: TextureStats
)

private class Samples(private val capacity: Int = 120) {
    private val values = LongArray(capacity)
    private var cursor = 0
    var size = 0
        private set

    fun add(value: Long) {
        values[cursor] = value
        cursor = (cursor + 1) % capacity
        size = minOf(size + 1, capacity)
    }

    fun percentile(percent: Int): Long? {
        if (size == 0) return null
        val sorted = values.copyOf(size).apply { sort() }
        return sorted[(size * percent + 99) / 100 - 1]
    }

    fun countAfter(since: Long): Int = (0 until size).count { values[it] > since }
}

/** Session-only aggregates. Never retain a bitmap, an input, a title, a
 * network destination or a file name. Sorting only happens on inspection. */
internal class Performance(private val now: () -> Long = { System.nanoTime() }) {
    private val start = now()
    private var boot: Long? = null
    private var ready: Long? = null
    private var firstRequest: Long? = null
    private var firstDraw: Long? = null
    private var lastDraw = -1L
    private var lastInput: Long? = null
    private var binary = false
    private var separate = false
    private var separateFiles = false
    private var requests = 0L
    private var unchanged = 0L
    private var frames = 0L
    private var displayed = 0L
    private var patches = 0L
    private var imageBytes = 0L
    private var copied = 0L
    private var equivalent = 0L
    private val decodeUs = Samples()
    private val inputs = Samples()
    private val draws = Samples()
    private val path = MutableStateFlow(Graphics())
    val graphics = path.asStateFlow()
    private val submitUs = Samples()
    private var swaps = 0L
    private var rebuilds = 0L
    private var clippedSwaps = 0L
    private var uploads = 0L
    private var textureBytes = 0L
    private var fullBytes = 0L
    private fun ms(ns: Long) = TimeUnit.NANOSECONDS.toMillis(ns)

    @Synchronized fun booting() { if (boot == null) boot = now() }
    @Synchronized fun ready() { if (ready == null) ready = now() }
    @Synchronized fun wire(dedicated: Boolean, files: Boolean = false) {
        binary = true
        separate = dedicated
        separateFiles = files
    }

    @Synchronized fun requested() {
        if (firstRequest == null) firstRequest = now()
        requests++
    }

    @Synchronized fun idle() { unchanged++ }
    @Synchronized fun input() { lastInput = now() }
    @Synchronized fun hidden() { lastInput = null }

    @Synchronized fun decoded(bytes: Int, durationNs: Long, patch: Boolean, copiedPixels: Int, totalPixels: Int) {
        frames++
        imageBytes += bytes
        decodeUs.add(TimeUnit.NANOSECONDS.toMicros(durationNs))
        if (patch) {
            patches++
            copied += copiedPixels * 4L
            equivalent += totalPixels * 4L
        }
    }

    // This is the next distinct view draw after the latest event. It can
    // include an unrelated change. It is not an X client or display fence.
    @Synchronized fun drawn(revision: Long, decodeStarted: Long) {
        if (revision <= lastDraw) return
        lastDraw = revision
        val t = now()
        if (firstDraw == null) firstDraw = t
        displayed++
        draws.add(t)
        val input = lastInput
        if (input != null && decodeStarted >= input) {
            inputs.add(ms(t - input))
            lastInput = null
        }
    }

    fun renderer(graphics: Graphics) {
        path.value = graphics
    }

    // Count actual swaps, including zoom without a new image. Only
    // successful swaps contribute to both texture and draw timing.
    @Synchronized fun swapped(
        revision: Long, decodeStarted: Long, rebuilt: Boolean, calls: Int,
        pixels: Int, area: Int, durationNs: Long, clipped: Boolean = false
    ) {
        swaps++
        if (rebuilt) rebuilds++
        if (clipped) clippedSwaps++
        uploads += calls
        textureBytes += pixels * 4L
        if (calls > 0) fullBytes += area * 4L
        submitUs.add(TimeUnit.NANOSECONDS.toMicros(durationNs))
        drawn(revision, decodeStarted)
    }

    @Synchronized fun snapshot(): SessionStats {
        val requested = firstRequest
        return SessionStats(
            boot?.let { ms(it - start) }, ready?.let { ms(it - (boot ?: start)) },
            if (requested != null) firstDraw?.let { ms(it - requested) } else null,
            binary, separate, separateFiles, requests, unchanged, frames, displayed, draws.countAfter(now() - 1_000_000_000L),
            patches, imageBytes, copied, equivalent, decodeUs.percentile(50), decodeUs.percentile(95),
            inputs.size, inputs.percentile(50), inputs.percentile(95),
            TextureStats(path.value, swaps, rebuilds, clippedSwaps, uploads, textureBytes, fullBytes,
                submitUs.percentile(50), submitUs.percentile(95))
        )
    }
}
