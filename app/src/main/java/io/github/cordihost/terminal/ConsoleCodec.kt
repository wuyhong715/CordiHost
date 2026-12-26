package io.github.cordihost.terminal

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.util.Base64

data class Packet(val type: String, val body: ByteArray) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

object ConsoleCodec {
    private const val MAX_LINE = 2 * 1024 * 1024
    const val MAX_CHUNK = 4096
    const val BULK = 65536
    private val bulkOut = setOf("FWRITE", "FPAGE", "AREPLY", "NETRX", "UDPRX", "TEXT", "SUBMIT", "TABIN")
    private val bulkIn = setOf("FOK", "ACALL", "NETTX", "UDPTX", "WINDOWS")
    private val packetType = Regex("[A-Z]{1,12}")

    fun guest(type: String, data: ByteArray = byteArrayOf()): ByteArray {
        require(data.size <= if (type in bulkOut) BULK + 32 else MAX_CHUNK)
        require(type.matches(packetType))
        return "CH1 $type ${Base64.getEncoder().encodeToString(data)}\n".toByteArray()
    }

    fun local(data: ByteArray): ByteArray {
        require(data.size in 1..MAX_CHUNK)
        return ByteArrayOutputStream().also {
            DataOutputStream(it).apply {
                writeShort(data.size)
                write(data)
            }
        }.toByteArray()
    }

    fun size(guest: Boolean, columns: Int, rows: Int): ByteArray {
        require(columns in 1..512 && rows in 1..256)
        if (guest) return guest("SIZE", "$columns $rows".toByteArray())
        return ByteArrayOutputStream().also {
            DataOutputStream(it).apply {
                writeShort(0)
                writeShort(columns)
                writeShort(rows)
            }
        }.toByteArray()
    }

    /** vm run mixes ordinary boot diagnostics with the hvc0 protocol. */
    fun read(stream: InputStream, consume: (Packet) -> Unit) {
        val buf = ByteArray(32768)
        val line = ByteArrayOutputStream()
        while (true) {
            val n = stream.read(buf)
            if (n < 0) {
                if (line.size() > 0) consume(Packet("LOG", line.toByteArray().take(512).toByteArray()))
                return
            }
            var start = 0
            for (pos in 0 until n) {
                if (buf[pos] != 10.toByte()) continue
                check(line.size() + pos - start <= MAX_LINE) { "控制台数据超过限制" }
                line.write(buf, start, pos - start)
                if (line.size() != 0) consume(decode(line.toByteArray()))
                line.reset()
                start = pos + 1
            }
            check(line.size() + n - start <= MAX_LINE) { "控制台数据超过限制" }
            line.write(buf, start, n - start)
        }
    }

    private fun decode(bytes: ByteArray): Packet {
        val line = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        val end = line.indexOf(' ', 4)
        if (!line.startsWith("CH1 ") || end !in 5..16) return Packet("LOG", bytes.copyOf(minOf(512, bytes.size)))
        val type = line.substring(4, end)
        val limit = when (type) {
            "JPEG", "PATCH" -> MAX_LINE
            in bulkIn -> 90 * 1024
            else -> 16384
        }
        if (line.length > limit) return Packet("LOG", "已忽略超长消息".toByteArray())
        return try {
            Packet(type, Base64.getDecoder().decode(line.substring(end + 1)))
        } catch (_: IllegalArgumentException) {
            Packet("LOG", "已忽略损坏的控制台消息".toByteArray())
        }
    }
}

/** Replay a bounded amount of output after rotation or switching tabs. */
class TerminalHistory(private val capacity: Int = 2 * 1024 * 1024) {
    private val data = ByteArray(capacity)
    private var end = 0L
    private var first = 0L

    @Synchronized
    fun clear() {
        first = end
        data.fill(0)
    }

    @Synchronized
    fun append(chunk: ByteArray) {
        val count = minOf(chunk.size, capacity)
        end += chunk.size
        first = maxOf(first, end - capacity)
        val index = ((end - count) % capacity).toInt()
        val part = minOf(count, capacity - index)
        chunk.copyInto(data, index, chunk.size - count, chunk.size - count + part)
        chunk.copyInto(data, 0, chunk.size - count + part)
    }

    @Synchronized
    fun after(cursor: Long): Pair<Long, ByteArray>? {
        val from = cursor.coerceIn(first, end)
        if (from == end) return null
        val length = minOf(end - from, 32768).toInt()
        val offset = (from % capacity).toInt()
        val part = minOf(capacity - offset, length)
        val bytes = ByteArray(length)
        data.copyInto(bytes, 0, offset, offset + part)
        data.copyInto(bytes, part, 0, length - part)
        return (from + length) to bytes
    }
}
