package io.github.cordihost

import io.github.cordihost.host.*
import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.Packet
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PerformanceTest {
    private val negotiated = ConsoleCodec.guest("WIREOK", "v2".toByteArray())

    @Test fun binaryFramesHonorLengthEvenForEmbeddedControlCharacters() {
        val body = ByteArray(65540) { it.toByte() }
        "CH1 BYE \nCH2 PATCH 0\n".toByteArray().copyInto(body, 1179)
        val stream = "booting\n".toByteArray() + negotiated + "CH2 FOK 65540\n".toByteArray() + body +
            "CH2 JPEG 0\nCH2 OUT 2\n\n\r".toByteArray() + ConsoleCodec.guest("BYE")
        for (chunk in listOf(1, 7, 511, 4096, 32768)) {
            val packets = mutableListOf<Packet>()
            val input = object : ByteArrayInputStream(stream) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(chunk, len))
            }
            ConsoleCodec.read(input) { packets.add(it) }
            assertEquals(listOf("LOG", "WIREOK", "FOK", "JPEG", "OUT", "BYE"), packets.map { it.type })
            assertArrayEquals(body, packets[2].body)
            assertEquals(0, packets[3].body.size)
            assertEquals("\n\r", packets[4].text())
        }
    }

    @Test fun rejectsOversizeTruncationAndNonDisplayMessagesOnTheFrameChannel() {
        for (line in listOf("CH2 PATCH -1", "CH2 FOK 65541", "CH2 JPEG 1500001", "CH2 HELLO 3",
            "CH2 TABOUT 5000", "CH2 NETTX 16389", "CH2 ACALL 00000000", "CH2 CLIP 0x1")) {
            assertThrows(line, IllegalStateException::class.java) {
                ConsoleCodec.read((negotiated + "$line\n".toByteArray()).inputStream()) {}
            }
        }
        assertThrows(EOFException::class.java) {
            ConsoleCodec.read("CH2 PATCH 10\nabc".byteInputStream(), true) {}
        }
        for (bad in listOf("CH2 OUT 2\nok", "CH1 BYE \n", "log\n", "CH2 FOK 4\n1234")) {
            assertThrows(IllegalStateException::class.java) {
                ConsoleCodec.read(bad.byteInputStream(), true) {}
            }
        }
        ConsoleCodec.read("CH2 JPEG 4\nabcd".byteInputStream(), true) { assertEquals("abcd", it.text()) }
    }

    @Test fun filePortAcceptsOnlyCompleteBoundedBinaryReplies() {
        for (bad in listOf("CH2 OUT 2\nok", "CH1 FOK MTIzNA==\n", "CH2 PATCH 4\nabcd", "CH2 FOK 65541\n",
            "CH2 FOK 3\nabc", "CH2 FERR 4\n1234", "CH2 FOK +4\n1234", "CH1 BYE \n", "0".repeat(33), "\n")) {
            assertThrows(IllegalStateException::class.java) {
                ConsoleCodec.readReplies(bad.byteInputStream()) { fail("Unexpected file reply") }
            }
        }
        for (bad in listOf("CH2 FOK 4\n123", "CH2 FOK 10")) {
            assertThrows(EOFException::class.java) { ConsoleCodec.readReplies(bad.byteInputStream()) { fail() } }
        }
        val body = ByteArray(ConsoleCodec.BULK + 4) { it.toByte() }
        val messages = "CH2 FOK 65540\n".toByteArray() + body + "CH2 FOK 4\n7890".toByteArray()
        for (chunk in listOf(1, 113, 32768)) {
            val input = object : ByteArrayInputStream(messages) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(chunk, len))
            }
            val packets = mutableListOf<Packet>()
            ConsoleCodec.readReplies(input) { packets.add(it) }
            assertEquals(listOf("FOK", "FOK"), packets.map { it.type })
            assertArrayEquals(body, packets[0].body)
            assertEquals("7890", packets[1].text())
        }
    }

    @Test fun performanceReflectsIndependentGuestPortRevocation() {
        val meter = Performance()
        for ((display, files) in listOf(true to true, false to true, true to false, false to false)) {
            meter.wire(display, files)
            val stats = meter.snapshot()
            assertTrue(stats.binary)
            assertEquals(display, stats.separateDisplay)
            assertEquals(files, stats.separateFiles)
        }
    }

    @Test fun sendingBulkDoesNotModifyBuffersAndDowngradesOnExistingDisks() {
        val bytes = ByteArray(65536) { (it % 251).toByte() }
        val sent = ConsoleCodec.chunk("FWRITE", 19, bytes)
        val legacy = ConsoleCodec.guest("FWRITE", ByteBuffer.allocate(65540).putInt(19).put(bytes).array())
        assertTrue(sent.size < legacy.size * 0.76)
        bytes.fill(0)
        assertArrayEquals(legacy, ConsoleCodec.legacy(sent))
        val header = ByteArray(23) { it.toByte() }
        assertArrayEquals(ConsoleCodec.guest("UDPRX", header + bytes.copyOf(503)),
            ConsoleCodec.legacy(ConsoleCodec.datagram(header, bytes, 503)))
        assertArrayEquals(ConsoleCodec.guest("NETRX", byteArrayOf(0, 0, 0, 1, 0, 0)),
            ConsoleCodec.legacy(ConsoleCodec.chunk("NETRX", 1, bytes, 2)))
        assertSame(legacy, ConsoleCodec.legacy(legacy))
        assertFalse(ConsoleCodec.interactive(sent))
        for (kind in listOf("VIEW", "FRAME", "X", "TABIN", "IN", "UNWATCH", "NATIVEOFF")) {
            assertTrue(ConsoleCodec.interactive(ConsoleCodec.guest(kind)))
        }
    }

    @Test fun everyHostToGuestBodySurvivesTheLinuxConsoleDriver() {
        val raw = ByteArray(65536) { it.toByte() }
        val plain = ConsoleCodec.chunk("FWRITE", 0x0f100f10, raw)
        val wire = ConsoleCodec.hvc(plain)
        assertFalse(wire.contains(15))
        val header = wire.indexOf(10)
        assertEquals("CH2 FWRITE 66056", String(wire, 0, header, Charsets.US_ASCII))
        assertEquals(66056, wire.size - header - 1)
        val decoded = ByteArray(65540)
        var n = header + 1
        for (i in decoded.indices) {
            val code = wire[n++]
            decoded[i] = if (code == 16.toByte()) (wire[n++] - 64).toByte() else code
        }
        assertEquals(n, wire.size)
        assertArrayEquals(ByteBuffer.allocate(65540).putInt(0x0f100f10).put(raw).array(), decoded)
        val tiny = ConsoleCodec.chunk("NETRX", 7, byteArrayOf(0, 1, 2, 3))
        assertSame(tiny, ConsoleCodec.hvc(tiny))
        val repeated = ConsoleCodec.chunk("NETRX", 8, ByteArray(16384) { 15 })
        assertArrayEquals(ConsoleCodec.legacy(repeated), ConsoleCodec.hvc(repeated))
        val control = ConsoleCodec.guest("IN", byteArrayOf(15, 16))
        assertSame(control, ConsoleCodec.hvc(control))
    }

    @Test fun inputTimingExcludesAlreadyDecodingFramesAndDuplicateDraws() {
        var elapsed = 50L
        val perf = Performance { elapsed * 1_000_000L }
        elapsed = 75
        perf.booting()
        elapsed = 300
        perf.ready()
        perf.wire(true)
        elapsed = 800
        perf.requested()
        elapsed = 900
        perf.input()
        perf.decoded(4096, 1400000, false, 0, 640000)
        elapsed = 940
        perf.drawn(1, 880000000)
        perf.drawn(1, 880000000)
        perf.requested()
        elapsed = 970
        perf.decoded(1536, 230000, true, 16384, 640000)
        perf.drawn(2, 943000000)
        val result = perf.snapshot()
        assertEquals(25L, result.preparingMs)
        assertEquals(225L, result.bootMs)
        assertEquals(140L, result.desktopMs)
        assertTrue(result.binary && result.separateDisplay)
        assertEquals(2, result.recentDraws)
        assertEquals(2L, result.displayed)
        assertEquals(65536L, result.patchBytesWritten)
        assertEquals(2560000L, result.fullCopyEquivalent)
        assertEquals(1, result.inputSamples)
        assertEquals(70L, result.nextDrawP95Ms)
        assertEquals(230L, result.decodeP50Us)
        assertEquals(1400L, result.decodeP95Us)
        elapsed += 1000
        assertEquals(0, perf.snapshot().recentDraws)
        perf.input()
        perf.hidden()
        perf.drawn(3, elapsed * 1000000)
        assertEquals(1, perf.snapshot().inputSamples)
        repeat(200) { i -> perf.decoded(100, i * 1000L, true, 2, 64) }
        assertEquals(193L, perf.snapshot().decodeP95Us)
    }

    @Test fun apronUpdatesCoverEveryTouchedNeighbourAndNothingElse() {
        for (mode in DesktopMode.entries) {
            val width = mode.width
            val height = mode.height
            for (x in listOf(0, 44, 127, 128, 256, width - 1)) {
                for (y in listOf(0, 55, 127, 128, height - 1)) {
                    val points = mutableSetOf<Pair<Int, Int>>()
                    TileGrid.forPatch(width, height, x, y, 1, 1) { col, row -> points.add(col to row) }
                    for (r in 0 until TileGrid.count(height)) for (c in 0 until TileGrid.count(width)) {
                        val hit = x in c * 128 - 1..(c + 1) * 128 && y in r * 128 - 1..(r + 1) * 128
                        assertEquals(hit, (c to r) in points)
                    }
                    assertTrue(points.size in 1..4)
                }
            }
        }
    }
}
