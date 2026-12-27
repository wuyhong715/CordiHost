package io.github.cordihost

import io.github.cordihost.avf.AssetSpec
import io.github.cordihost.avf.GuestImage
import io.github.cordihost.avf.unpackSparse
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SparseDiskTest {
    private val blockSize = 65536
    private val payload = ByteArray(blockSize) { (it % 241).toByte() }
    private val logical = ByteArray(blockSize) + payload + ByteArray(blockSize)

    private fun image(): ByteArray = ByteBuffer.allocate(64 + blockSize)
        .order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0xed26ff3a.toInt())
            putShort(1).putShort(0).putShort(28).putShort(12)
            putInt(blockSize).putInt(3).putInt(3).putInt(0)
            fun chunk(kind: Int, size: Int) {
                putShort(kind.toShort()).putShort(0).putInt(1).putInt(12 + size)
            }
            chunk(0xcac3, 0)
            chunk(0xcac1, blockSize)
            put(payload)
            chunk(0xcac3, 0)
        }.array()

    private fun hash(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun decode(input: ByteArray, expected: ByteArray = input, existing: Boolean = false): ByteArray {
        val file = File.createTempFile("debian", ".img")
        try {
            val entry = AssetSpec("root.img", logical.size.toLong(), hash(logical), expected.size.toLong(), hash(expected))
            val progress = mutableListOf<Long>()
            RandomAccessFile(file, "rw").use {
                if (existing) it.write(1)
                unpackSparse(input.inputStream(), it, entry) { n -> progress.add(n) }
            }
            assertEquals(entry.packedSize, progress.last())
            assertTrue(progress.zipWithNext().all { (a, b) -> a <= b })
            return file.readBytes()
        } finally { file.delete() }
    }

    @Test fun headerAndContentAreAuthenticatedAndHolesReadAsZero() {
        val bytes = image()
        assertArrayEquals(logical, decode(bytes))
        val changed = bytes.clone().also { it[234]++ }
        assertThrows(IllegalStateException::class.java) { decode(changed, bytes) }
        assertThrows(EOFException::class.java) { decode(bytes.copyOf(200), bytes) }
        assertThrows(IllegalStateException::class.java) { decode(bytes + byteArrayOf(0), bytes) }
        assertThrows(IllegalArgumentException::class.java) { decode(bytes, existing = true) }
    }

    @Test fun malformedChunkCannotWriteOutsideLogicalDiskEvenWithMatchingHash() {
        for ((offset, value) in listOf(0 to 0, 4 to 2, 8 to 0, 12 to 4096, 16 to 4, 20 to 0, 24 to 1,
            28 to 0xcac2, 32 to -1, 32 to 0, 36 to 13, 44 to 3, 48 to -1, 48 to 65536)) {
            val bad = image()
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            assertThrows("offset $offset -> $value", IllegalStateException::class.java) { decode(bad) }
        }
    }

    @Test fun versionTwoRequiresTheSparseStreamLengthAndDigest() {
        val files = JSONObject()
        for (name in GuestImage.names) files.put(name, JSONObject()
            .put("length", if (name == "root.img") GuestImage.DISK_SIZE else 240L)
            .put("sha256", "b".repeat(64)))
        val manifest = JSONObject().put("format", 2).put("params", "console=hvc0")
            .put("kernelVersion", "6.12").put("files", files)
        fun read() = GuestImage.parse(manifest.toString())
        val root = files.getJSONObject("root.img")
        root.put("encoding", "android-sparse-v1").put("packedLength", 600L).put("packedSha256", "a".repeat(64))
        assertEquals(600L, read().files.last().packedSize)
        assertNull(read().files.last().gzipMembers)
        root.put("gzipMembers512K", org.json.JSONArray("[249]"))
        assertEquals(listOf(249), read().files.last().gzipMembers)
        for (bad in listOf("[]", "[10]", "[9999999]", "[200, 49]")) {
            root.put("gzipMembers512K", org.json.JSONArray(bad))
            assertThrows(IllegalArgumentException::class.java) { read() }
        }
        root.remove("gzipMembers512K")
        root.put("packedLength", Long.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) { read() }
        root.put("packedLength", 600L).put("packedSha256", "missing")
        assertThrows(IllegalArgumentException::class.java) { read() }
    }
}
