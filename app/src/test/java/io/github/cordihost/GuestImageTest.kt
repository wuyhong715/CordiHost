package io.github.cordihost

import io.github.cordihost.avf.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestImageTest {
    @Test fun fixedDirectoryAndBoundedConfig() {
        val id = "1a".repeat(16)
        assertEquals("cordihost-10300-$id", GuestImage.folder(10300, id))
        for (bad in listOf("..", "../$id", "a".repeat(33), "A".repeat(32), "/etc", "")) {
            assertThrows(IllegalArgumentException::class.java) { GuestImage.folder(10300, bad) }
        }
        val image = GuestImage("console=hvc0", "linux", emptyList())
        assertThrows(IllegalArgumentException::class.java) { image.config("/dir", -64) }
        val config = JSONObject(image.config("/dir", 1536))
        assertEquals("/dir/kernel", config.getString("kernel"))
        assertEquals(1536, config.getInt("memory_mib"))
        assertEquals("console=hvc0", config.getString("params"))
        val internet = JSONObject(image.config("/dir", 32768, internet = true))
        assertEquals("console=hvc0 cordihost.public=1", internet.getString("params"))
        assertEquals(32768, internet.getInt("memory_mib"))
        val protectedConfig = JSONObject(image.config("/dir", 1536, protectedVm = true))
        assertTrue(protectedConfig.getBoolean("protected"))
        assertThrows(IllegalArgumentException::class.java) { image.config("/dir", 65536) }
        assertFalse(config.getBoolean("protected"))
        assertEquals("hvc0", config.getString("console_input_device"))
        assertEquals("*", config.getString("platform_version"))
        assertEquals("/dir/root.img", config.getJSONArray("disks").getJSONObject(0).getString("image"))
    }

    @Test fun rejectUnboundedManifestAndRequireAllFiles() {
        val files = JSONObject()
        for (name in GuestImage.names) {
            files.put(name, JSONObject().put("length", if (name == "root.img") GuestImage.DISK_SIZE else 2048L)
                .put("sha256", "a".repeat(64)))
        }
        val manifest = JSONObject().put("format", 1).put("params", "console=hvc0")
            .put("kernelVersion", "6.12").put("files", files)
        assertEquals(3, GuestImage.parse(manifest.toString()).files.size)
        files.getJSONObject("kernel").put("length", Long.MAX_VALUE)
        assertThrows(IllegalArgumentException::class.java) { GuestImage.parse(manifest.toString()) }
    }

    @Test fun sparseCopyIncludesZeroTailAndRejectsMismatchOrExtraBytes() {
        val file = File.createTempFile("cordihost", ".img")
        try {
            val data = ByteArray(196608)
            data[7] = 5
            val hash = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            val spec = AssetSpec("root.img", data.size.toLong(), hash)
            fun write(bytes: ByteArray) = RandomAccessFile(file, "rw").use {
                it.setLength(0)
                unpackSparse(bytes.inputStream(), it, spec) {}
            }
            write(data)
            assertArrayEquals(data, file.readBytes())
            assertThrows(IllegalStateException::class.java) { write(data + byteArrayOf(1)) }
            assertThrows(java.io.EOFException::class.java) { write(data.copyOf(1024)) }
            assertThrows(IllegalStateException::class.java) { write(ByteArray(data.size)) }
        } finally { file.delete() }
    }
}
