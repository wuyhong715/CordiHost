package io.github.cordihost.avf

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.GZIPInputStream

/**
 * Read the APK sequentially, inflate at most two independent gzip members at
 * once and hand the sparse decoder the original byte stream in order. Only
 * the calling thread touches the APK, SHA-256, progress or destination file.
 */
internal class MemberInputStream(
    source: InputStream,
    private val packedSize: Long,
    private val sizes: List<Int>,
    workers: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 2)
) : InputStream() {
    companion object {
        const val MEMBER = 512 * 1024

        fun validate(packedSize: Long, sizes: List<Int>) {
            require(packedSize > 0 && (packedSize - 1) / MEMBER + 1 == sizes.size.toLong())
            // Deflate can expand incompressible input slightly.
            require(sizes.all { it in 20..MEMBER + 4096 })
        }
    }

    init {
        require(workers in 1..2)
        validate(packedSize, sizes)
    }

    private class Slot(capacity: Int) {
        val compressed = ByteArray(capacity)
        val bytes = ByteArray(MEMBER)
        var size = 0

        fun inflate(count: Int, length: Int): Slot {
            val data = ByteArrayInputStream(compressed, 0, count)
            DataInputStream(GZIPInputStream(data, 32768)).use {
                it.readFully(bytes, 0, length)
                // Also force CRC and uncompressed length verification.
                if (it.read() != -1) throw IOException("镜像分段长度不符")
            }
            size = length
            return this
        }
    }

    private val input = DataInputStream(source)
    private val pool = Executors.newFixedThreadPool(workers) { task ->
        Thread(task, "debian-inflate").apply { isDaemon = true }
    }
    private val window = minOf(workers + 1, sizes.size)
    private val capacity = sizes.max()
    private val pending = ArrayDeque<Future<Slot>>(window)
    private var index = 0
    private var current: Slot? = null
    private var cursor = 0
    private var closed = false
    private var done = false

    private fun schedule(slot: Slot) {
        if (index == sizes.size) return
        val count = sizes[index]
        val length = minOf(packedSize - index * MEMBER.toLong(), MEMBER.toLong()).toInt()
        input.readFully(slot.compressed, 0, count)
        pending.addLast(pool.submit<Slot> { slot.inflate(count, length) })
        index++
    }

    private fun active(): Slot? {
        if (closed) throw IOException("镜像读取已停止")
        if (done) return null
        val slot = current
        if (slot == null) repeat(window) { schedule(Slot(capacity)) }
        else if (cursor < slot.size) return slot
        else schedule(slot)
        if (pending.isEmpty()) {
            if (input.read() != -1) throw IOException("镜像包含多余数据")
            done = true
            return null
        }
        return try {
            pending.removeFirst().get().also {
                current = it
                cursor = 0
            }
        } catch (error: ExecutionException) {
            throw IOException("镜像分段解压失败", error.cause)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("镜像读取已中断", error)
        }
    }

    override fun read(): Int {
        val slot = active() ?: return -1
        return slot.bytes[cursor++].toInt() and 255
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        val slot = active() ?: return -1
        val count = minOf(length, slot.size - cursor)
        slot.bytes.copyInto(buffer, offset, cursor, cursor + count)
        cursor += count
        return count
    }

    override fun close() {
        if (closed) return
        closed = true
        pool.shutdownNow()
        pending.clear()
        current = null
        input.close()
    }
}
