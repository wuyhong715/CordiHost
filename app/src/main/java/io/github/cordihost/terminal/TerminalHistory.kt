package io.github.cordihost.terminal

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** A bounded replay ring per PTY. Allocate pages as they fill, so a prompt
 * in a background tab doesn't immediately reserve the whole 2 MiB. */
class TerminalHistory(private val capacity: Int = 2 * 1024 * 1024) {
    init { require(capacity > 0) }

    private val pages = arrayOfNulls<ByteArray>((capacity - 1) / PAGE + 1)
    private val changed = MutableStateFlow(0L)
    private var end = 0L
    private var first = 0L
    // Observers and tests also read the ring. Only a completed xterm write
    // counts as having handled a program's terminal queries.
    @get:Synchronized
    internal var parsedThrough = 0L
        private set

    @Synchronized
    internal fun parsed(position: Long) {
        parsedThrough = maxOf(parsedThrough, position)
    }

    internal val allocatedBytes get() = synchronized(this) { pages.sumOf { it?.size ?: 0 } }

    @Synchronized
    fun clear() {
        first = end
        for (page in pages) page?.fill(0)
        pages.fill(null)
    }

    @Synchronized
    fun append(chunk: ByteArray, skip: Int = 0) {
        require(skip in 0..chunk.size)
        val available = chunk.size - skip
        if (available == 0) return
        val count = minOf(available, capacity)
        end += available
        first = maxOf(first, end - capacity)
        var source = chunk.size - count
        visit(end - count, count) { slot, offset, length ->
            val page = pages[slot] ?: ByteArray(minOf(PAGE, capacity - slot * PAGE)).also { pages[slot] = it }
            chunk.copyInto(page, offset, source, source + length)
            source += length
        }
        changed.value = end
    }

    fun after(cursor: Long): Pair<Long, ByteArray>? = read(cursor, 0L)

    @Synchronized
    private fun read(cursor: Long, splitAt: Long): Pair<Long, ByteArray>? {
        val from = cursor.coerceIn(first, end)
        if (from == end) return null
        // Do not mix already parsed bytes with fresh output, even if both
        // fit in one block. A wrapped ring may have evicted all the replay.
        val until = if (from < splitAt) minOf(end, splitAt) else end
        val length = minOf(until - from, 32768).toInt()
        val bytes = ByteArray(length)
        var target = 0
        visit(from, length) { slot, offset, count ->
            checkNotNull(pages[slot]).copyInto(bytes, target, offset, offset + count)
            target += count
        }
        return (from + length) to bytes
    }

    private inline fun visit(position: Long, count: Int, part: (Int, Int, Int) -> Unit) {
        var index = (position % capacity).toInt()
        var remaining = count
        while (remaining > 0) {
            val offset = index % PAGE
            val length = minOf(remaining, PAGE - offset, capacity - index)
            part(index / PAGE, offset, length)
            remaining -= length
            index += length
            if (index == capacity) index = 0
        }
    }

    internal suspend fun awaitAfter(cursor: Long, splitAt: Long): Pair<Long, ByteArray> {
        while (true) {
            // Observe first, so an append between the read and subscription
            // wakes us immediately. A clear can leave no bytes to deliver.
            val observed = changed.value
            read(cursor, splitAt)?.let { return it }
            changed.first { it != observed }
        }
    }

    private companion object { const val PAGE = 16 * 1024 }
}

/** One owner per WebView document, confined to the UI thread. A pause cancels
 * the reader, not the pending write. Only xterm's completion grants credit. */
internal class TerminalOutput(private val history: TerminalHistory) {
    private val replayEnd = history.parsedThrough
    var replaying = false
        private set
    private var cursor = 0L
    private var sent = 0L
    private val acknowledged = MutableStateFlow(0L)

    fun acknowledge(sequence: Long) {
        if (sequence != sent || sequence == acknowledged.value) return
        history.parsed(cursor)
        acknowledged.value = sequence
    }

    suspend fun next(): ByteArray {
        if (acknowledged.value != sent) acknowledged.first { it == sent }
        val (next, bytes) = history.awaitAfter(cursor, replayEnd)
        currentCoroutineContext().ensureActive()
        replaying = next <= replayEnd
        cursor = next
        sent++
        return bytes
    }
}
