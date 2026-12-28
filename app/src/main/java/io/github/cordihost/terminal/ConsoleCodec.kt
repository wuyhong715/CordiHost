package io.github.cordihost.terminal

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.util.Base64

data class Packet(val type: String, val body: ByteArray) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

/** The guest can revoke either output port without resetting the console. */
internal data class WireMode(val display: Boolean, val files: Boolean) {
    val option get() = "v2" + (if (display) " display" else "") + (if (files) " files" else "")

    companion object {
        fun parse(option: String): WireMode? = when (option) {
            "v2" -> WireMode(false, false)
            "v2 display" -> WireMode(true, false)
            "v2 files" -> WireMode(false, true)
            "v2 display files" -> WireMode(true, true)
            else -> null
        }
    }
}

object ConsoleCodec {
    private const val MAX_LINE = 2 * 1024 * 1024
    const val MAX_CHUNK = 4096
    const val BULK = 65536
    private val bulkOut = setOf("FWRITE", "FZWRITE", "FPAGE", "AREPLY", "NETRX", "UDPRX", "TEXT", "SUBMIT", "TABIN")
    private val bulkIn = setOf("FOK", "ACALL", "NETTX", "UDPTX", "WINDOWS")
    private val packetType = Regex("[A-Z]{1,12}")

    fun guest(type: String, data: ByteArray = byteArrayOf()): ByteArray {
        require(data.size <= if (type in bulkOut) BULK + 32 else MAX_CHUNK)
        require(type.matches(packetType))
        return "CH1 $type ${Base64.getEncoder().encodeToString(data)}\n".toByteArray()
    }

    // Queued bulk packets carry their original bytes. Only a legacy peer
    // pays for encoding them, on the writer thread and never on the UI.
    internal fun chunk(type: String, id: Int, data: ByteArray, count: Int = data.size): ByteArray {
        require(type == "FWRITE" || type == "FZWRITE" || type == "NETRX" || type == "UDPRX")
        require(count in 0..minOf(data.size, BULK + 28))
        val prefix = "CH2 $type ${count + 4}\n".toByteArray()
        return ByteBuffer.allocate(prefix.size + count + 4)
            .put(prefix).putInt(id).put(data, 0, count).array()
    }

    internal fun datagram(header: ByteArray, data: ByteArray, count: Int): ByteArray {
        require(header.size in 5..24 && count in 0..minOf(data.size, 65507))
        val prefix = "CH2 UDPRX ${count + header.size}\n".toByteArray()
        return ByteBuffer.allocate(prefix.size + header.size + count)
            .put(prefix).put(header).put(data, 0, count).array()
    }

    /** The Linux hvc console driver consumes Ctrl-O before the tty layer,
     * even in raw mode. Quote it and DLE on the host-to-guest direction.
     * The reverse path and dedicated display port remain byte-transparent. */
    internal fun hvc(message: ByteArray): ByteArray {
        if (message.size < 4 || message[2] != '2'.code.toByte()) return message
        val start = message.indexOf(10) + 1
        require(start in 8..33)
        var extra = 0
        for (i in start until message.size) {
            if (message[i] == 15.toByte() || message[i] == 16.toByte()) extra++
        }
        if (extra == 0) return message
        val size = message.size - start
        // Adversarial or repetitive contents cannot expand beyond Base64.
        if (extra * 3 > size) return legacy(message)
        val end = (5 until start).first { message[it] == 32.toByte() }
        val kind = String(message, 4, end - 4, Charsets.US_ASCII)
        val header = "CH2 $kind ${size + extra}\n".toByteArray()
        val result = header.copyOf(header.size + size + extra)
        var n = header.size
        for (i in start until message.size) {
            val byte = message[i]
            if (byte == 15.toByte() || byte == 16.toByte()) {
                result[n++] = 16
                result[n++] = (byte + 64).toByte()
            } else result[n++] = byte
        }
        return result
    }

    internal fun legacy(message: ByteArray): ByteArray {
        if (message.size < 4 || message[2] != '2'.code.toByte()) return message
        val end = message.indexOf(10)
        require(end in 7..32)
        val header = String(message, 0, end, Charsets.US_ASCII).split(' ')
        require(header.size == 3 && header[0] == "CH2" && header[2].toInt() == message.size - end - 1)
        return guest(header[1], message.copyOfRange(end + 1, message.size))
    }

    // Never reorder a file transaction, TCP close/ACK/data or two events
    // targeting the same X11 or PTY session.
    private val inputKinds = setOf("X", "VIEW", "FRAME", "APP", "OPENFILE", "TEXT", "SUBMIT", "WINDOWS",
        "CLIPREAD", "FOCUS", "MINIMIZE", "MAXIMIZE", "RESTORE", "IN", "SIZE", "TABIN", "TABSIZE",
        "TABOPEN", "TABCLOSE", "WIRE", "UNWATCH", "NATIVEOFF")

    internal fun interactive(message: ByteArray): Boolean {
        if (message.size < 7 || message[0] != 'C'.code.toByte() || message[1] != 'H'.code.toByte()) return false
        for (i in 5 until minOf(17, message.size)) {
            if (message[i] == 32.toByte()) return String(message, 4, i - 4, Charsets.US_ASCII) in inputKinds
        }
        return false
    }

    fun local(data: ByteArray, offset: Int = 0, count: Int = data.size - offset): ByteArray {
        require(count in 1..MAX_CHUNK && offset in 0..data.size-count)
        return ByteBuffer.allocate(2 + count).putShort(count.toShort()).put(data, offset, count).array()
    }

    fun size(guest: Boolean, columns: Int, rows: Int): ByteArray {
        require(columns in 1..512 && rows in 1..256)
        if (guest) return guest("SIZE", "$columns $rows".toByteArray())
        return ByteBuffer.allocate(6).putShort(0).putShort(columns.toShort()).putShort(rows.toShort()).array()
    }

    private val binaryLimits = mapOf(
        "JPEG" to 1500000, "PATCH" to 1500008, "OUT" to MAX_CHUNK, "TABOUT" to MAX_CHUNK + 4,
        "FOK" to BULK + 4, "ACALL" to BULK + 32, "NETTX" to 16384 + 4, "UDPTX" to BULK + 24,
        "WINDOWS" to BULK, "CLIP" to 8192 + 8
    )

    private enum class Source { CONSOLE, DISPLAY, REPLIES }

    fun read(stream: InputStream, framesOnly: Boolean = false, consume: (Packet) -> Unit) =
        parse(stream, if (framesOnly) Source.DISPLAY else Source.CONSOLE, consume)

    internal fun readReplies(stream: InputStream, consume: (Packet) -> Unit) =
        parse(stream, Source.REPLIES, consume)

    /** Boot messages and control stay on CH1. After WIREOK a CH2 header
     * gives the exact raw byte count. Newlines in its body are ordinary data. */
    private fun parse(stream: InputStream, source: Source, consume: (Packet) -> Unit) {
        val buf = ByteArray(32768)
        val line = ByteArrayOutputStream(128)
        val dedicated = source != Source.CONSOLE
        var binary = dedicated
        var start = 0
        var end = 0
        while (true) {
            if (start == end) {
                end = stream.read(buf)
                start = 0
                if (end == -1) {
                    if (line.size() > 0) {
                        if (dedicated) throw EOFException("独立通道消息头不完整")
                        consume(Packet("LOG", line.toByteArray().copyOf(minOf(512, line.size()))))
                    }
                    return
                }
                check(end > 0)
            }
            var pos = start
            while (pos < end && buf[pos] != 10.toByte()) pos++
            check(line.size() + pos - start <= (if (dedicated) 32 else MAX_LINE)) { "控制台数据超过限制" }
            line.write(buf, start, pos - start)
            start = pos
            if (pos == end) continue
            start++
            if (line.size() == 0) {
                check(!dedicated) { "独立通道消息头为空" }
                continue
            }
            val bytes = line.toByteArray()
            line.reset()
            if (binary && bytes.size >= 4 && bytes[0] == 'C'.code.toByte() &&
                bytes[1] == 'H'.code.toByte() && bytes[2] == '2'.code.toByte() && bytes[3] == 32.toByte()) {
                check(bytes.size <= 32) { "二进制帧头过长" }
                val header = String(bytes, Charsets.US_ASCII).split(' ')
                check(header.size == 3 && header[2].length in 1..7 && header[2].all { it in '0'..'9' })
                val type = header[1]
                val length = header[2].toInt()
                when (source) {
                    Source.DISPLAY -> check(type == "JPEG" || type == "PATCH") { "显示通道消息无效" }
                    Source.REPLIES -> check(type == "FOK" && length >= 4) { "文件回复无效" }
                    Source.CONSOLE -> Unit
                }
                check(length <= (binaryLimits[type] ?: -1)) { "二进制消息不受支持或过长" }
                val body = ByteArray(length)
                var filled = minOf(length, end - start)
                buf.copyInto(body, 0, start, start + filled)
                start += filled
                while (filled < length) {
                    val n = stream.read(body, filled, length - filled)
                    if (n <= 0) throw EOFException("二进制消息中断")
                    filled += n
                }
                consume(Packet(type, body))
            } else {
                check(!dedicated) { "独立通道数据无效" }
                val packet = decode(bytes)
                if (packet.type == "WIREOK" && WireMode.parse(packet.text()) != null) {
                    binary = true
                }
                consume(packet)
            }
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
