package io.github.cordihost

import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.Session
import io.github.cordihost.terminal.TerminalHistory
import io.github.cordihost.terminal.TerminalTabs
import io.github.cordihost.terminal.TerminalTabsState
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Uses Session's real send queue, reader and closing path with an in-memory peer. */
class TerminalTabsTest {
    private class Peer(guest: Boolean) : Session(guest) {
        override val files: WorkspaceFiles? = null
        private val inbound = LinkedBlockingQueue<Packet>()
        private val sent = LinkedBlockingQueue<ByteArray>()
        private val children = LinkedBlockingQueue<Peer>()
        private val end = Packet("EOF", byteArrayOf())
        override val output = object : OutputStream() {
            override fun write(b: Int) = error("Expected a frame")
            override fun write(b: ByteArray, off: Int, len: Int) {
                sent.add(b.copyOfRange(off, off + len))
            }
        }
        override fun anotherLocalPty() = Peer(false).also { children.add(it) }
        fun child() = checkNotNull(children.poll(5, TimeUnit.SECONDS))
        fun put(text: String) { inbound.add(Packet("OUT", text.toByteArray())) }
        fun take() = checkNotNull(sent.poll(5, TimeUnit.SECONDS))
        fun packet(type: String): ByteArray {
            val packets = mutableListOf<Packet>()
            ConsoleCodec.read(take().inputStream()) { packets.add(it) }
            val packet = packets.single()
            assertEquals(type, packet.type)
            return packet.body
        }
        override fun receive(consume: (Packet) -> Unit) {
            consume(Packet(if (guest) "HELLO" else "LOCAL", byteArrayOf()))
            while (true) {
                val packet = checkNotNull(inbound.poll(15, TimeUnit.SECONDS))
                if (packet === end) return
                consume(packet)
            }
        }
        override fun disconnect() { inbound.add(end) }
    }

    private fun runWithPeer(
        root: Peer, multi: Boolean = true, test: suspend (TerminalTabs, Peer) -> Unit
    ) = runBlocking {
        val tabs = TerminalTabs()
        val pump = launch(Dispatchers.Default) {
            tabs.run(root) { packet ->
                if (packet.type in setOf("LOCAL", "HELLO")) tabs.ready(multi)
                else tabs.receive(packet)
            }
        }
        try {
            waitFor(tabs) { it.selectedId == 1 }
            assertArrayEquals(ConsoleCodec.size(root.guest, 80, 24), root.take())
            test(tabs, root)
        } finally {
            tabs.disconnect(root)
            withTimeout(5000) { pump.join() }
        }
    }

    private suspend fun waitFor(tabs: TerminalTabs, condition: (TerminalTabsState) -> Boolean) =
        withTimeout(5000) { tabs.view.first { condition(it) } }

    private fun tag(id: Int) = ByteBuffer.allocate(4).putInt(id).array()
    private fun TerminalHistory.text() = after(0)?.second?.toString(Charsets.UTF_8)

    @Test fun guestOutputAndInputRemainScopedToTheOriginalPty() = runWithPeer(Peer(true)) { tabs, root ->
        val first = tabs.view.value.history
        tabs.receive(Packet("OUT", "first".toByteArray()))
        tabs.open()
        assertArrayEquals(tag(2), root.packet("TABOPEN"))
        tabs.receive(Packet("TABOK", tag(77)))
        assertTrue(tabs.view.value.opening)
        assertEquals(1, tabs.view.value.selectedId)
        tabs.receive(Packet("TABOK", tag(2)))
        val second = tabs.view.value.history
        assertNotSame(first, second)
        assertEquals(2, tabs.view.value.selectedId)
        assertArrayEquals(tag(2) + "80 24".toByteArray(), root.packet("TABSIZE"))
        tabs.receive(Packet("TABOUT", tag(2) + "second".toByteArray()))
        tabs.receive(Packet("OUT", " in background".toByteArray()))
        assertEquals("second", second.text())
        assertEquals("first in background", first.text())
        assertEquals(setOf(1), tabs.view.value.unread)
        tabs.keys(first, "stale paste".toByteArray())
        tabs.resize(first, 90, 42)
        tabs.resize(second, 100, 31)
        assertArrayEquals(tag(2) + "100 31".toByteArray(), root.packet("TABSIZE"))
        // Repeated fits during one keyboard transition do not queue a
        // resize before the next input or signal SIGWINCH to the shell.
        repeat(10) { tabs.resize(second, 100, 31) }
        val data = ByteArray(65536) { it.toByte() }
        tabs.keys(second, data)
        val replay = ByteArrayOutputStream()
        while (replay.size() < data.size) {
            val frame = root.packet("TABIN")
            assertTrue(frame.size <= ConsoleCodec.MAX_CHUNK)
            assertArrayEquals(tag(2), frame.copyOf(4))
            replay.write(frame, 4, frame.size - 4)
        }
        assertArrayEquals(data, replay.toByteArray())
        tabs.select(1)
        assertTrue(tabs.view.value.unread.isEmpty())
        assertSame(first, tabs.view.value.history)
        assertEquals("100 31", String(root.packet("SIZE")))
        tabs.keys(second, "hidden".toByteArray())
        tabs.keys(first, "visible".toByteArray())
        assertEquals("visible", String(root.packet("IN")))
    }

    @Test fun guestOutlivesLastPtyAndRejectsStaleFrames() = runWithPeer(Peer(true)) { tabs, root ->
        tabs.close(1)
        assertArrayEquals(tag(1), root.packet("TABCLOSE"))
        tabs.receive(Packet("TABEND", tag(1)))
        assertTrue(tabs.view.value.items.isEmpty())
        assertTrue(tabs.view.value.canOpen)
        tabs.open()
        assertArrayEquals(tag(2), root.packet("TABOPEN"))
        tabs.receive(Packet("TABFAIL", tag(2)))
        assertFalse(tabs.view.value.opening)
        assertNotNull(tabs.view.value.warning)
        tabs.open()
        assertArrayEquals(tag(3), root.packet("TABOPEN"))
        tabs.receive(Packet("TABOK", tag(3)))
        assertEquals(3, tabs.view.value.selectedId)
        tabs.receive(Packet("OUT", "stale".toByteArray()))
        tabs.receive(Packet("TABOUT", tag(2) + "stale".toByteArray()))
        tabs.receive(Packet("TABEND", tag(1)))
        tabs.receive(Packet("TABEND", byteArrayOf()))
        assertNull(tabs.view.value.history.text())
        assertEquals(listOf(3), tabs.view.value.items)
        assertNull(tabs.view.value.warning)
    }

    @Test fun guestMustAdvertiseTabSupport() = runWithPeer(Peer(true), multi = false) { tabs, root ->
        assertFalse(tabs.view.value.canOpen)
        tabs.open()
        tabs.close(1)
        tabs.receive(Packet("TABEND", tag(1)))
        tabs.keys(tabs.view.value.history, "pwd".toByteArray())
        assertEquals("pwd", String(root.packet("IN")))
        assertEquals(1, tabs.view.value.selectedId)
    }

    @Test fun nativeFirstShellMayExitBeforeOtherTabsAndNewShells() =
        runWithPeer(Peer(false), multi = false) { tabs, first ->
            assertTrue(tabs.view.value.canOpen)
            tabs.open()
            val second = first.child()
            val tab = waitFor(tabs) { it.selectedId == 2 }
            assertArrayEquals(ConsoleCodec.size(false, 80, 24), second.take())
            first.put("background")
            waitFor(tabs) { 1 in it.unread }
            first.close()
            waitFor(tabs) { it.items == listOf(2) }
            tabs.keys(tab.history, "alive".toByteArray())
            assertArrayEquals(ConsoleCodec.local("alive".toByteArray()), second.take())
            tabs.open()
            val third = first.child()
            waitFor(tabs) { it.selectedId == 3 }
            tabs.close(3)
            waitFor(tabs) { it.items == listOf(2) && it.selectedId == 2 }
            assertFalse(third.send(byteArrayOf(0)))
            assertSame(tab.history, tabs.view.value.history)
            tabs.close(2)
            waitFor(tabs) { !it.supported && it.selectedId == null }
            assertFalse(second.send(byteArrayOf(0)))
        }
}
