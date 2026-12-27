package io.github.cordihost

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.avf.GuestImage
import io.github.cordihost.avf.GuestStore
import io.github.cordihost.avf.MemberInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.system.measureNanoTime
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuestDiskTest {
    /** Compare the same APK members with and without overlap. This is
     * inflation and hashing only. The test below does the full disk install. */
    @Test fun compareOrderedInflationOnIdenticalAssets() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val disk = assets.open("guest/manifest.json").bufferedReader().use {
            GuestImage.parse(it.readText()).files.last()
        }
        val members = checkNotNull(disk.gzipMembers)
        val output = ByteArray(MemberInputStream.MEMBER)
        val input = ByteArray(members.max())
        fun read(parallel: Boolean, count: Int): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            DataInputStream(assets.open("guest/root.img.chz")).use { source ->
                if (parallel) {
                    DataInputStream(MemberInputStream(source, disk.packedSize, members)).use { data ->
                        repeat(count) {
                            data.readFully(output)
                            digest.update(output)
                        }
                    }
                } else {
                    repeat(count) { i ->
                        source.readFully(input, 0, members[i])
                        val compressed = ByteArrayInputStream(input, 0, members[i])
                        DataInputStream(GZIPInputStream(compressed, 32768)).use {
                            it.readFully(output)
                            assertEquals(-1, it.read())
                        }
                        digest.update(output)
                    }
                }
            }
            return digest.digest()
        }
        assertArrayEquals(read(false, 16), read(true, 16))
        val reference = read(false, 256)
        for (parallel in listOf(false, true, true, false, false, true)) {
            val ns = measureNanoTime { assertArrayEquals(reference, read(parallel, 256)) }
            Log.i("CordiCheck", "Inflate and hash 128 MiB parallel=$parallel timeUs=${ns / 1000}")
        }
    }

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
