package io.github.cordihost

import io.github.cordihost.terminal.*
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class ConsoleTest {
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
