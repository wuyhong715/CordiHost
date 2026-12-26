package io.github.cordihost

import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.avf.GuestImage
import io.github.cordihost.avf.GuestStore
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestDiskTest {
    @Test
    fun unpackSignedAssetsAndReopenWithoutOverwritingTheDisk() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parent = Files.createTempDirectory(context.cacheDir.toPath(), "guest-test-").toFile()
        val instance = "1b".repeat(16)
        val store = GuestStore(context, instance, parent)
        try {
            assertEquals(0, store.diskCapacity())
            var last = ""
            val config = store.prepare(1024) { last = it }
            assertEquals("root.img 100", last)
            assertEquals(4, store.diskCapacity())
            val object1 = JSONObject(config.readText())
            val root = File(object1.getJSONArray("disks").getJSONObject(0).getString("image"))
            assertEquals(GuestImage.DISK_SIZE, root.length())
            assertEquals("hvc0", object1.getString("console_input_device"))
            val marker = "persistent user file".toByteArray()
            RandomAccessFile(root, "rw").use { disk ->
                disk.seek(1024L + 56)
                assertEquals(0x53, disk.read())
                assertEquals(0xef, disk.read())
                disk.seek(GuestImage.DISK_SIZE - marker.size)
                disk.write(marker)
            }
            val updated = store.prepare(8192, 32, true) { fail("Existing disk was unpacked again") }
            assertEquals(8192, JSONObject(updated.readText()).getInt("memory_mib"))
            assertTrue(JSONObject(updated.readText()).getString("params").endsWith("cordihost.public=1"))
            assertEquals(32, store.diskCapacity())
            store.prepare(1536, 4) { fail("A disk must not be shrunk or reformatted") }
            assertEquals(32, store.diskCapacity())
            RandomAccessFile(root, "r").use { disk ->
                disk.seek(GuestImage.DISK_SIZE - marker.size)
                val actual = ByteArray(marker.size)
                disk.readFully(actual)
                assertArrayEquals(marker, actual)
            }
            store.delete()
            assertEquals(0, store.diskCapacity())
        } finally {
            parent.deleteRecursively()
        }
    }
}
