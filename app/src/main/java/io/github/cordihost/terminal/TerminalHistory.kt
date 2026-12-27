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

    @Synchronized
    fun after(cursor: Long): Pair<Long, ByteArray>? {
        val from = cursor.coerceIn(first, end)
        if (from == end) return null
        val length = minOf(end - from, 32768).toInt()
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

    internal suspend fun awaitAfter(cursor: Long): Pair<Long, ByteArray> {
        while (true) {
            // Observe first, so an append between the read and subscription
            // wakes us immediately. A clear can leave no bytes to deliver.
            val observed = changed.value
            after(cursor)?.let { return it }
            changed.first { it != observed }
        }
    }

    private companion object { const val PAGE = 16 * 1024 }
}

/** One owner per WebView document, confined to the UI thread. A pause cancels
 * the reader, not the pending write. Only xterm's completion grants credit. */
internal class TerminalOutput(private val history: TerminalHistory) {
    private var cursor = 0L
    private var sent = 0L
    private val acknowledged = MutableStateFlow(0L)

    fun acknowledge(sequence: Long) {
        if (sequence == sent) acknowledged.value = sequence
    }

    suspend fun next(): ByteArray {
        if (acknowledged.value != sent) acknowledged.first { it == sent }
        val (next, bytes) = history.awaitAfter(cursor)
        currentCoroutineContext().ensureActive()
        cursor = next
        sent++
        return bytes
    }
}
