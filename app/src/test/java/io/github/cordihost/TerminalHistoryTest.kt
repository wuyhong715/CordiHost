package io.github.cordihost

import io.github.cordihost.terminal.TerminalHistory
import io.github.cordihost.terminal.TerminalOutput
import kotlin.random.Random
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class TerminalHistoryTest {
    @Test fun idleShellsOnlyRetainThePagesTheyHaveUsed() {
        val tabs = List(8) { TerminalHistory() }
        assertEquals(0, tabs.sumOf { it.allocatedBytes })
        for (tab in tabs) tab.append("cordi $ ".toByteArray())
        assertEquals(8 * 16384, tabs.sumOf { it.allocatedBytes })
        val active = tabs.first()
        active.append(ByteArray(3 * 1024 * 1024))
        assertEquals(2 * 1024 * 1024, active.allocatedBytes)
        active.clear()
        assertEquals(0, active.allocatedBytes)
        assertNull(active.after(0))
    }

    @Test fun tagsAndPartialPagesDoNotLeakIntoReplay() {
        val random = Random(351)
        for (capacity in listOf(1, 5, 16383, 16384, 16385, 33137, 82342)) {
            val history = TerminalHistory(capacity)
            var expected = byteArrayOf()
            var end = 0L
            repeat(90) { i ->
                if (i % 19 == 18) {
                    history.clear()
                    expected = byteArrayOf()
                }
                val payload = random.nextBytes(random.nextInt(1, capacity * 2 + 1))
                val header = if (i % 2 == 0) random.nextBytes(4) else byteArrayOf()
                history.append(header + payload, skip = header.size)
                end += payload.size
                val combined = expected + payload
                expected = combined.copyOfRange(maxOf(0, combined.size - capacity), combined.size)
                val first = end - expected.size
                val from = random.nextLong(first, end)
                for (cursor in listOf(0L, from)) {
                    var position = cursor
                    var index = maxOf(0L, cursor - first).toInt()
                    while (index < expected.size) {
                        val (next, bytes) = checkNotNull(history.after(position))
                        assertTrue(bytes.size in 1..32768)
                        assertArrayEquals(expected.copyOfRange(index, index + bytes.size), bytes)
                        index += bytes.size
                        assertEquals(first + index, next)
                        position = next
                    }
                    assertNull(history.after(position))
                }
                assertTrue(history.allocatedBytes <= capacity)
            }
        }
    }

    @Test fun oneBlockInFlightSurvivesPauseAndIgnoresStaleAcknowledgements() = runBlocking {
        val history = TerminalHistory()
        val output = TerminalOutput(history)
        val data = Random(21).nextBytes(70000)
        val first = async(start = CoroutineStart.UNDISPATCHED) { output.next() }
        assertFalse(first.isCompleted)
        history.append(data)
        assertArrayEquals(data.copyOf(32768), withTimeout(3000) { first.await() })
        val paused = async(start = CoroutineStart.UNDISPATCHED) { output.next() }
        assertFalse(paused.isCompleted)
        paused.cancelAndJoin()
        val resumed = async(start = CoroutineStart.UNDISPATCHED) { output.next() }
        output.acknowledge(2)
        yield()
        assertFalse(resumed.isCompleted)
        output.acknowledge(1)
        assertArrayEquals(data.copyOfRange(32768, 65536), withTimeout(3000) { resumed.await() })
        val last = async(start = CoroutineStart.UNDISPATCHED) { output.next() }
        output.acknowledge(1)
        yield()
        assertFalse(last.isCompleted)
        output.acknowledge(2)
        assertArrayEquals(data.copyOfRange(65536, 70000), withTimeout(3000) { last.await() })
        // A replacement document starts from the ring's beginning and has
        // its own sequence. A late acknowledgement doesn't unblock it.
        val reloaded = TerminalOutput(history)
        assertArrayEquals(data.copyOf(32768), withTimeout(3000) { reloaded.next() })
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { reloaded.next() }
        output.acknowledge(3)
        yield()
        assertFalse(waiting.isCompleted)
        waiting.cancelAndJoin()
    }

    @Test fun clearingWhilePausedDoesNotSpinOrReplayDiscardedBytes() = runBlocking {
        val history = TerminalHistory()
        history.append(byteArrayOf(1, 2))
        history.clear()
        val output = TerminalOutput(history)
        val first = async(start = CoroutineStart.UNDISPATCHED) { output.next() }
        assertFalse(first.isCompleted)
        history.append(byteArrayOf(1, 2, 3, 4), skip = 4)
        assertFalse(first.isCompleted)
        history.append(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(3), withTimeout(3000) { first.await() })
    }

    @Test fun onlyAcknowledgedBytesAreReplayWhenAViewIsRecreated() = runBlocking {
        val history = TerminalHistory()
        history.append("old\u001b[6n".toByteArray())
        history.after(0) // Reading for a test or diagnostic is not a terminal acknowledgement.
        val first = TerminalOutput(history)
        assertEquals("old\u001b[6n", String(first.next()))
        assertFalse(first.replaying)
        first.acknowledge(2)
        assertEquals(0L, history.parsedThrough)
        first.acknowledge(1)
        history.append("new\u001b[6n".toByteArray())
        assertEquals("new\u001b[6n", String(first.next()))
        // This write never finished. It must still be allowed to request a reply.
        val replacement = TerminalOutput(history)
        assertEquals("old\u001b[6n", String(replacement.next()))
        assertTrue(replacement.replaying)
        replacement.acknowledge(1)
        assertEquals("new\u001b[6n", String(replacement.next()))
        assertFalse(replacement.replaying)
        replacement.acknowledge(2)
        assertEquals(14L, history.parsedThrough)
    }

    @Test fun replaySurvivesPageBoundariesAndWrappingButNeverConsumesNewBytes() = runBlocking {
        val history = TerminalHistory(40_000)
        val first = TerminalOutput(history)
        history.append(ByteArray(40_000) { 1 })
        repeat(2) { index ->
            first.next()
            first.acknowledge(index + 1L)
        }
        history.append(ByteArray(100) { 2 })
        val resumed = TerminalOutput(history)
        assertArrayEquals(ByteArray(32768) { 1 }, resumed.next())
        assertTrue(resumed.replaying)
        resumed.acknowledge(1)
        assertEquals(40_000L, history.parsedThrough)
        assertArrayEquals(ByteArray(39_900 - 32768) { 1 }, resumed.next())
        assertTrue(resumed.replaying)
        resumed.acknowledge(2)
        assertArrayEquals(ByteArray(100) { 2 }, resumed.next())
        assertFalse(resumed.replaying)
        resumed.acknowledge(3)

        val evicted = TerminalOutput(history)
        history.append(ByteArray(45_000) { 3 })
        assertArrayEquals(ByteArray(32768) { 3 }, evicted.next())
        assertFalse(evicted.replaying)
        history.clear()
        history.append("prompt".toByteArray())
        val cleared = TerminalOutput(history)
        assertEquals("prompt", String(cleared.next()))
        assertFalse(cleared.replaying)
    }
}
