package io.github.cordihost

import io.github.cordihost.avf.MemberInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Random
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class MemberInputTest {
    private val size = MemberInputStream.MEMBER
    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(bytes) }
    }.toByteArray()

    @Test fun mixedReadsPreserveMemberOrderWithShortSourceReadsAndIncompleteTail() {
        val random = Random(14)
        val raw = List(8) { index ->
            val bytes = ByteArray(if (index == 7) 31 else size) { index.toByte() }
            if (index % 2 == 0) random.nextBytes(bytes)
            bytes
        }
        val members = raw.map(::gzip)
        val index = members.map { it.size }
        val content = ByteArrayOutputStream().apply { members.forEach(::write) }.toByteArray()
        val expected = ByteArrayOutputStream().apply { raw.forEach(::write) }.toByteArray()
        for (threads in 1..2) {
            val input = object : ByteArrayInputStream(content) {
                override fun read(buffer: ByteArray, off: Int, len: Int) =
                    super.read(buffer, off, minOf(len, 613))
            }
            val stream = MemberInputStream(input, expected.size.toLong(), index, threads)
            stream.use {
                val buffer = ByteArray(71003)
                val actual = ByteArrayOutputStream()
                actual.write(it.read())
                assertEquals(0, it.read(buffer, 4, 0))
                while (true) {
                    val n = it.read(buffer, 3, buffer.size - 3)
                    if (n < 0) break
                    actual.write(buffer, 3, n)
                }
                assertArrayEquals(expected, actual.toByteArray())
                assertEquals(-1, it.read())
                assertEquals(-1, it.read(buffer))
            }
            stream.close()
            assertThrows(IOException::class.java) { stream.read() }
        }
    }

    @Test fun exactBoundaryAndEarlyCloseDoNotReadBeyondTheBoundedWindow() {
        val part = gzip(ByteArray(size) { 45 })
        val index = List(10) { part.size }
        val input = ByteArrayInputStream(ByteArrayOutputStream().apply { repeat(10) { write(part) } }.toByteArray())
        MemberInputStream(input, 10L * size, index, 2).use {
            assertEquals(45, it.read())
            assertEquals(7 * part.size, input.available())
        }
        MemberInputStream(part.inputStream(), size.toLong(), listOf(part.size)).use {
            assertArrayEquals(ByteArray(size) { 45 }, it.readBytes())
        }
    }

    @Test fun oversizedLengthsTruncationCorruptionAndExtraBytesFailClosed() {
        val part = gzip(ByteArray(73) { 9 })
        val index = listOf(part.size)
        fun read(bytes: ByteArray, length: Long = 73) =
            MemberInputStream(bytes.inputStream(), length, index).use { it.readBytes() }
        for (bad in listOf(emptyList(), listOf(0), listOf(Int.MAX_VALUE), index + index)) {
            assertThrows(IllegalArgumentException::class.java) { MemberInputStream.validate(73, bad) }
        }
        assertThrows(IOException::class.java) { read(part.copyOf(part.size - 1)) }
        assertThrows(IOException::class.java) { read(part + 0.toByte()) }
        assertThrows(IOException::class.java) { read(part, 72) }
        assertThrows(IOException::class.java) { read(part, 74) }
        assertThrows(IOException::class.java) { read(part.clone().apply { this[size - 8]++ }) }
    }
}
