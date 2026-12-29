package io.github.cordihost

import io.github.cordihost.host.PreviewPort
import io.github.cordihost.terminal.DirectPreview
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class DirectPreviewTest {
    @Test fun forwardsLoopbackTrafficInBothDirections() = runBlocking {
        ServerSocket(0).use { guest ->
            val phone = freePort()
            val relay = DirectPreview()
            val guestExchange = async(Dispatchers.IO) {
                guest.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    val request = ByteArray(4)
                    input.readFully(request)
                    output.write("pong".toByteArray(StandardCharsets.US_ASCII))
                    output.flush()
                }
            }
            try {
                relay.preview(PreviewPort(phone, guest.localPort))
                withTimeout(5000) {
                    Socket("127.0.0.1", phone).use { client ->
                        client.getOutputStream().write("ping".toByteArray(StandardCharsets.US_ASCII))
                        client.getOutputStream().flush()
                        val response = ByteArray(4)
                        client.getInputStream().readFully(response)
                        assertEquals("pong", String(response, StandardCharsets.US_ASCII))
                    }
                }
                guestExchange.await()
            } finally {
                relay.close()
                guestExchange.cancel()
            }
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun java.io.InputStream.readFully(buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val count = read(buffer, offset, buffer.size - offset)
            check(count > 0) { "socket closed before relay completed" }
            offset += count
        }
    }
}
