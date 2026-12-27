package io.github.cordihost.terminal

import java.io.Closeable
import java.nio.ByteBuffer
import java.util.zip.Deflater

/** Counts file payload only. The request id, CH2 header and hvc0 escapes are separate. */
internal data class UploadStats(val payloadBytes: Long, val compressedBlocks: Long)

/** Only compress Android-to-Debian file data. Each block is independent so a
 * retry, cancellation or switch to raw bytes needs no shared dictionary. */
internal class UploadBlocks(private val enabled: Boolean) : Closeable {
    private var compressor: Deflater? = null
    private lateinit var scratch: ByteArray
    private var skipBytes = 0
    private var bytes = 0L
    private var compressed = 0L

    fun packet(id: Int, data: ByteArray, count: Int): ByteArray {
        require(count in 1..minOf(data.size, ConsoleCodec.BULK))
        if (skipBytes > 0) {
            skipBytes = (skipBytes - count).coerceAtLeast(0)
        } else if (enabled && count >= 4096) {
            val codec = compressor ?: Deflater(Deflater.BEST_SPEED).also {
                compressor = it
                scratch = ByteArray(ConsoleCodec.BULK * 7 / 8)
            }
            codec.reset()
            codec.setInput(data, 0, count)
            codec.finish()
            // Include the original length in the 7/8 budget. If the output
            // is too large there is no need to finish compressing this block.
            val size = codec.deflate(scratch, 4, count * 7 / 8 - 4) + 4
            if (codec.finished()) {
                ByteBuffer.wrap(scratch).putInt(count)
                bytes += size
                compressed++
                return ConsoleCodec.chunk("FZWRITE", id, scratch, size)
            }
            // Avoid spending CPU on each block of media or compressed archives.
            // Periodically probe again for mixed files, e.g. a source tarball.
            skipBytes = 7 * ConsoleCodec.BULK
        }
        bytes += count
        return ConsoleCodec.chunk("FWRITE", id, data, count)
    }

    fun stats() = UploadStats(bytes, compressed)

    override fun close() {
        compressor?.end()
        compressor = null
    }
}
