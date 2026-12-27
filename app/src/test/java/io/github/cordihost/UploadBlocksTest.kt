package io.github.cordihost

import io.github.cordihost.terminal.*
import java.nio.ByteBuffer
import java.util.Random
import java.util.zip.InflaterInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UploadBlocksTest {
    private val script = "console.log('你好');\n".toByteArray().let { line ->
        ByteArray(ConsoleCodec.BULK) { line[it % line.size] }
    }

    @Test fun eachCompressedBlockIsIndependentAndOwnsItsBytes() {
        UploadBlocks(true).use { encoder ->
            val first = encoder.packet(15, script, script.size)
            val next = encoder.packet(16, ByteArray(4096) { 16 }, 4096)
            for ((packet, id, original) in listOf(Triple(first, 15, script), Triple(next, 16, ByteArray(4096) { 16 }))) {
                val start = packet.indexOf(10) + 1
                val length = packet.size - start
                assertEquals("CH2 FZWRITE $length\n", String(packet, 0, start, Charsets.US_ASCII))
                assertTrue(length - 4 <= original.size * 7 / 8)
                val header = ByteBuffer.wrap(packet, start, 8)
                assertEquals(id, header.int)
                assertEquals(original.size, header.int)
                val inflated = InflaterInputStream(packet.inputStream(start + 8, length - 8)).use { it.readBytes() }
                assertArrayEquals(original, inflated)
                assertFalse(ConsoleCodec.hvc(packet).contains(15))
                val body = packet.copyOfRange(start, packet.size)
                assertArrayEquals(ConsoleCodec.guest("FZWRITE", body), ConsoleCodec.legacy(packet))
            }
            assertEquals(2L, encoder.stats().compressedBlocks)
        }
    }

    @Test fun rawForSmallOrIncompressibleDataAndProbeMixedFilesAgain() {
        val noise = ByteArray(script.size).also { Random(1049L).nextBytes(it) }
        UploadBlocks(true).use { encoder ->
            assertArrayEquals(ConsoleCodec.chunk("FWRITE", 1, script, 4095), encoder.packet(1, script, 4095))
            assertArrayEquals(ConsoleCodec.chunk("FWRITE", 2, noise), encoder.packet(2, noise, noise.size))
            repeat(7) { assertArrayEquals(ConsoleCodec.chunk("FWRITE", 3, script), encoder.packet(3, script, script.size)) }
            assertEquals(0L, encoder.stats().compressedBlocks)
            assertEquals(4095L + 8 * script.size, encoder.stats().payloadBytes)
            assertTrue(encoder.packet(4, script, script.size).size < script.size)
            assertEquals(1L, encoder.stats().compressedBlocks)
            assertThrows(IllegalArgumentException::class.java) { encoder.packet(6, script, 0) }
            assertThrows(IllegalArgumentException::class.java) { encoder.packet(6, script, script.size + 1) }
        }
    }

    @Test fun guestMustAdvertiseCompressionAndSupportModernShares() = runBlocking {
        for (modern in listOf(false, true)) for (zlib in listOf(false, true)) {
            val kinds = mutableListOf<String>()
            lateinit var files: GuestFiles
            files = GuestFiles(modern, { true }, { bytes ->
                val line = String(ConsoleCodec.legacy(bytes), Charsets.US_ASCII)
                val kind = line.split(' ')[1]
                kinds.add(kind)
                val body = java.util.Base64.getDecoder().decode(line.trim().substringAfterLast(' '))
                files.receive(Packet("FOK", body.copyOf(4)))
                true
            }, zlib)
            var count = 0L
            files.put("sample.js", script.inputStream()) { count = it }
            assertEquals(script.size.toLong(), count)
            assertEquals("FPUT", kinds.first())
            assertEquals("FSAVE", kinds.last())
            val expected = if (modern && zlib) "FZWRITE" else "FWRITE"
            assertTrue(kinds.size >= 3 && kinds.drop(1).dropLast(1).all { it == expected })
            files.close()
        }
    }
}
