package io.github.cordihost

import io.github.cordihost.host.ProcessErrors
import io.github.cordihost.terminal.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ConsoleTest {
    private class QueuedSession : Session(true) {
        override val files: WorkspaceFiles? = null
        val delivered = ByteArrayOutputStream()
        private val last = CountDownLatch(1)
        override val output = object : OutputStream() {
            override fun write(b: Int) {
                delivered.write(b)
                if (b == 2) last.countDown()
            }
        }
        override fun receive(consume: (Packet) -> Unit) {
            check(last.await(8, TimeUnit.SECONDS))
        }
        override fun disconnect() = last.countDown()

        fun fill(): Int {
            var n = 0
            while (send(byteArrayOf(1))) check(++n < 10000)
            return n
        }
    }

    @Test fun fullQueueWaitsForCapacityAndPreservesOrder() = runBlocking {
        QueuedSession().use { channel ->
            val n = channel.fill()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { channel.enqueue(byteArrayOf(2)) }
            assertFalse(waiting.isCompleted)
            val pump = launch { channel.run {} }
            assertTrue(withTimeout(10000) { waiting.await() })
            pump.join()
            assertArrayEquals(ByteArray(n) { 1 } + byteArrayOf(2), channel.delivered.toByteArray())
        }
    }

    @Test fun inputBypassesAFullBulkLaneButCannotStarveIt() = runBlocking {
        QueuedSession().use { channel ->
            val bulk = channel.fill()
            val input = List(18) { ConsoleCodec.guest("X", "key $it".toByteArray()) }
            input.forEach { assertTrue(channel.send(it)) }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { channel.enqueue(byteArrayOf(2)) }
            assertFalse(queued.isCompleted)
            channel.run {}
            assertTrue(queued.await())
            val expected = ByteArrayOutputStream()
            input.forEachIndexed { index, packet ->
                if (index == 8 || index == 16) expected.write(1)
                expected.write(packet)
            }
            expected.write(ByteArray(bulk - 2) { 1 })
            expected.write(2)
            assertArrayEquals(expected.toByteArray(), channel.delivered.toByteArray())
            assertFalse(channel.send(input.first()))
        }
    }

    @Test fun shutdownUnblocksPendingSenders() = runBlocking {
        val channel = QueuedSession()
        channel.fill()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { channel.enqueue(byteArrayOf(2)) }
        assertFalse(waiting.isCompleted)
        channel.close()
        assertFalse(withTimeout(2000) { waiting.await() })
        assertFalse(channel.send(byteArrayOf(3)))
    }

    @Test fun vmDiagnosticsAreBoundedAndSeparateFromProtocolTraffic() {
        val stderr = "discard".repeat(1024) + "\nCH2 JPEG 999999\n/virtual/disk/vm.json failed"
        val detail = ProcessErrors(stderr.byteInputStream(), "stderr-test")
            .failureDetail("/virtual/disk" to "[磁盘]")
        assertTrue(detail.endsWith("[磁盘]/vm.json failed"))
        assertFalse(detail.contains("/virtual/disk"))
        assertTrue(detail.length in 321..4096)
    }

    @Test fun fragmentedConsoleAndBootNoise() {
        val frame = ByteArray(90000) { it.toByte() }
        val wire = "Created VM\nCH1 OUT !\nCH1 HELLO ZGViaWFuLTEzIGFybTY0IHYx\r\n".toByteArray() +
            ConsoleCodec.guest("OUT", "中文".toByteArray()) +
            ("CH1 JPEG " + java.util.Base64.getEncoder().encodeToString(frame) + "\n").toByteArray()
        val stream = object : ByteArrayInputStream(wire) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 113))
        }
        val packets = mutableListOf<Packet>()
        ConsoleCodec.read(stream) { packets.add(it) }
        assertEquals(listOf("LOG", "LOG", "HELLO", "OUT", "JPEG"), packets.map { it.type })
        assertEquals("debian-13 arm64 v1", packets[2].text())
        assertEquals("中文", packets[3].text())
        assertArrayEquals(frame, packets[4].body)
    }

    @Test fun negotiatesOnlyAvailablePortsAndAllowsIndependentRevocation() {
        for (option in listOf("v2", "v2 display", "v2 files", "v2 display files")) {
            val mode = checkNotNull(WireMode.parse(option))
            assertEquals(option, mode.option)
            val session = object : LinuxSession() {
                override val output = ByteArrayOutputStream()
                override val smallConsoleReads = true
                override fun openDisplay(consume: (Packet) -> Unit) = mode.display
                override fun openReplies(consume: (Packet) -> Unit): Boolean {
                    checkNotNull(files)
                    return mode.files
                }
                override fun receive(consume: (Packet) -> Unit) {
                    val caps = "share-v2 wire-v2e display-port-v1 reply-port-v1"
                    val stream = ConsoleCodec.guest("CAPS", caps.toByteArray()) +
                        ConsoleCodec.guest("WIREOK", option.toByteArray()) + "CH2 OUT 2\nok".toByteArray() +
                        ConsoleCodec.guest("WIREOK", "v2".toByteArray()) +
                        ConsoleCodec.guest("WIREOK", "v2 files".toByteArray())
                    readConsole(stream.inputStream(), consume)
                }
                override fun disconnect() { files?.close() }
                fun feed(consume: (Packet) -> Unit) = receive(consume)
            }
            session.use {
                val packets = mutableListOf<Packet>()
                session.feed {
                    if (it.type == "OUT") assertEquals(mode.files, session.files?.dedicatedReplies)
                    packets.add(it)
                }
                assertEquals(listOf("CAPS", "WIREOK", "OUT", "WIREOK"), packets.map { it.type })
                assertEquals("ok", packets[2].text())
                assertFalse(checkNotNull(session.files).dedicatedReplies)
            }
        }
        for (invalid in listOf("v1", "v2 files display", "v2 files files", "v2  display", "v2 files ")) {
            assertNull(WireMode.parse(invalid))
        }
    }

    @Test fun boundInputAndResize() {
        assertArrayEquals(byteArrayOf(0, 0, 1, 0, 0, 35), ConsoleCodec.size(false, 256, 35))
        assertArrayEquals(byteArrayOf(0, 1, 3), ConsoleCodec.local(byteArrayOf(3)))
        assertThrows(IllegalArgumentException::class.java) { ConsoleCodec.size(true, 5000, 1) }
        assertThrows(IllegalArgumentException::class.java) { ConsoleCodec.guest("IN", ByteArray(4097)) }
        assertThrows(IllegalStateException::class.java) {
            ConsoleCodec.read(ByteArray(2097153).inputStream()) {}
        }
    }

    @Test fun rotatingViewsOnlyReplayBoundedOutput() {
        val history = TerminalHistory(5)
        history.append("abc".toByteArray())
        val (cursor, bytes) = history.after(0)!!
        assertEquals("abc", String(bytes))
        history.append("def".toByteArray())
        assertEquals("def", String(history.after(cursor)!!.second))
        assertEquals("bcdef", String(history.after(0)!!.second))
        history.append("0123456".toByteArray())
        assertEquals("23456", String(history.after(0)!!.second))
        history.clear()
        assertNull(history.after(cursor))
        history.append("ok".toByteArray())
        assertEquals("ok", String(history.after(0)!!.second))
    }
}
