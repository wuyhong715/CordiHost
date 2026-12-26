package io.github.cordihost.terminal

import java.net.ProtocolException
import java.nio.ByteBuffer

/** DNS over TCP prefixes each message with its unsigned, big-endian length.
 * A console frame can contain any fraction or number of DNS requests. Keep
 * one bounded request per connection and resolve complete messages in order. */
internal class TcpDnsFrames {
    private val buffer = ByteBuffer.allocate(MAX_QUERY + 2)
    private var size = 0
    val complete get() = buffer.position() == 0

    suspend fun receive(packet: ByteArray, offset: Int, query: suspend (ByteArray) -> Unit) {
        var cursor = offset
        while (cursor < packet.size) {
            val needed = 2 + size - buffer.position()
            val count = minOf(needed, packet.size - cursor)
            buffer.put(packet, cursor, count)
            cursor += count
            if (buffer.position() != 2 + size) continue
            if (size == 0) {
                size = buffer.getShort(0).toInt() and 65535
                if (size !in 12..MAX_QUERY) throw ProtocolException("Invalid DNS request length")
            } else {
                val body = buffer.array().copyOfRange(2, size + 2)
                size = 0
                buffer.clear()
                query(body)
            }
        }
    }

    companion object {
        const val MAX_QUERY = 4096

        fun reply(answer: ByteArray): ByteArray {
            if (answer.size !in 12..65535) throw ProtocolException("Invalid DNS answer length")
            return ByteBuffer.allocate(2 + answer.size).putShort(answer.size.toShort()).put(answer).array()
        }
    }
}
