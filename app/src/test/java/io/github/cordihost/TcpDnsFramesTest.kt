package io.github.cordihost

import io.github.cordihost.terminal.TcpDnsFrames
import java.net.ProtocolException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TcpDnsFramesTest {
    @Test fun splitPrefixAndPipelinedRequestsRemainSeparate() = runBlocking {
        val first = ByteArray(27) { it.toByte() }
        val second = ByteArray(4096) { (it % 251).toByte() }
        val data = TcpDnsFrames.reply(first) + TcpDnsFrames.reply(second)
        for (stride in listOf(1, 2, 11, 25, 1450, data.size)) {
            val frames = TcpDnsFrames()
            val received = mutableListOf<ByteArray>()
            for (start in data.indices step stride) {
                val packet = ByteArray(4) + data.copyOfRange(start, minOf(start + stride, data.size))
                frames.receive(packet, 4) { received.add(it) }
                if (start == 0 && stride == 1) assertFalse(frames.complete)
            }
            assertTrue(frames.complete)
            assertEquals(2, received.size)
            assertArrayEquals(first, received.first())
            assertArrayEquals(second, received.last())
        }
    }

    @Test fun boundQuerySizesAndPreserveUnsignedAnswerLengths() {
        for (size in listOf(0, 1, 11, 4097, 65535)) {
            assertThrows(ProtocolException::class.java) {
                runBlocking {
                    TcpDnsFrames().receive(ByteBuffer.allocate(2).putShort(size.toShort()).array(), 0) {
                        fail("Unexpected question")
                    }
                }
            }
        }
        val response = TcpDnsFrames.reply(ByteArray(65535))
        assertArrayEquals(byteArrayOf(-1, -1), response.copyOf(2))
        assertThrows(ProtocolException::class.java) { TcpDnsFrames.reply(ByteArray(65536)) }
    }
}
