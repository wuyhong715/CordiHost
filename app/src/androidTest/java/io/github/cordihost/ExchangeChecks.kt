package io.github.cordihost

import androidx.test.platform.app.InstrumentationRegistry
import io.github.cordihost.terminal.GuestFiles
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

/** Exercise the actual hvc0 path, including the request id and every byte
 * value across multiple reads. The middle block must use safe CH1 fallback. */
internal fun checkConsoleBytes(files: WorkspaceFiles) = runBlocking(Dispatchers.IO) {
    val sample = ByteArray(2 * 65536 + 257) {
        if (it in 65536 until 131072) 15 else it.toByte()
    }
    val name = "console-bytes.bin"
    require(files is GuestFiles)
    val raw = files.upload(name, sample.inputStream(), compress = false) {}
    assertEquals(0L, raw.compressedBlocks)
    assertEquals(sample.size.toLong(), raw.payloadBytes)
    val output = ByteArrayOutputStream()
    files.get(files.find(name), output) {}
    assertArrayEquals(sample, output.toByteArray())
    android.util.Log.i("CordiCheck", "All 256 byte values and repeated control bytes crossed hvc0 intact")
    compareUploads(files)
}

/** Time the write through FSAVE. Validate every read-back outside the timed
 * interval. Alternate order and keep raw, compressed and random data separate. */
private suspend fun compareUploads(files: GuestFiles) {
    val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
    val script = assets.open("terminal/xterm.js").use { it.readBytes() }
    val noise = ByteArray(script.size).also { java.util.Random(1049L).nextBytes(it) }
    val folder = ".upload-check"
    files.mkdir(folder)
    for ((label, sample) in listOf("xterm" to script, "random" to noise)) {
        for ((i, auto) in listOf(false, true, true, false, false, true).withIndex()) {
            val path = "$folder/$label-$i"
            var written = 0L
            android.util.Log.i("CordiCheck", "Start upload sample=$label trial=$i auto=$auto")
            val start = android.os.SystemClock.elapsedRealtimeNanos()
            val stats = files.upload(path, sample.inputStream(), auto) {
                assertTrue(it > written && it <= sample.size)
                written = it
            }
            val us = (android.os.SystemClock.elapsedRealtimeNanos() - start) / 1000L
            assertEquals(sample.size.toLong(), written)
            if (auto && label == "xterm") {
                assertTrue(stats.compressedBlocks > 0)
                assertTrue(stats.payloadBytes < sample.size)
            } else {
                assertEquals(0L, stats.compressedBlocks)
                assertEquals(sample.size.toLong(), stats.payloadBytes)
            }
            val output = ByteArrayOutputStream()
            android.util.Log.i("CordiCheck", "Read back sample=$label trial=$i")
            files.get(files.find(path), output, folder) {}
            assertArrayEquals(sample, output.toByteArray())
            android.util.Log.i("CordiCheck", "Upload sample=$label trial=$i auto=$auto bytes=$written " +
                "payload=${stats.payloadBytes} compressed=${stats.compressedBlocks} putUs=$us")
        }
    }
}

/** Exercise both live backends with binary data, a multibyte name and a conflict. */
internal fun roundTrip(files: WorkspaceFiles) = runBlocking(Dispatchers.IO) {
    val bytes = ByteArray(327_681) { (it % 251).toByte() }
    val name = "测试项目 01.bin"
    var received = 0L
    files.put(name, bytes.inputStream()) { received = it }
    assertEquals(bytes.size.toLong(), received)
    val file = files.list().single { it.name == name }
    assertEquals(bytes.size.toLong(), file.bytes)
    val overwritten = runCatching { files.put(name, "other".byteInputStream()) {} }
    assertTrue(overwritten.exceptionOrNull()?.message.orEmpty().contains("同名文件"))
    val copy = ByteArrayOutputStream()
    files.get(file, copy) {}
    assertArrayEquals(bytes, copy.toByteArray())
    val folder = "项目 02"
    files.mkdir(folder)
    assertTrue(files.find(folder).directory)
    assertTrue(runCatching { files.mkdir(folder) }.isFailure)
    files.put("$folder/$name", "nested".byteInputStream()) {}
    val nested = files.find("$folder/$name")
    copy.reset()
    files.get(nested, copy, folder) {}
    assertEquals("nested", copy.toString("UTF-8"))
    assertEquals(file, files.find(name))
    // Exercise both live transports above the old 32 MiB ceiling, keeping
    // only one data block and the digests in the test process.
    val size = 33L * 1024 * 1024 + 11
    val sourceHash = MessageDigest.getInstance("SHA-256")
    val targetHash = MessageDigest.getInstance("SHA-256")
    val source = object : InputStream() {
        private var position = 0L
        override fun read(): Int = error("Expected bulk reads")
        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (position == size) return -1
            val n = minOf(size - position, len.toLong()).toInt()
            buffer.fill((position shr 16).toByte(), off, off + n)
            sourceHash.update(buffer, off, n)
            position += n
            return n
        }
    }
    val target = object : OutputStream() {
        override fun write(b: Int) = error("Expected bulk writes")
        override fun write(buffer: ByteArray, off: Int, len: Int) = targetHash.update(buffer, off, len)
    }
    val large = "$folder/large.bin"
    android.util.Log.i("CordiCheck", "Streaming $size bytes into " + files.javaClass.simpleName)
    val uploadAt = android.os.SystemClock.elapsedRealtime()
    files.put(large, source) { received = it }
    val uploadMs = android.os.SystemClock.elapsedRealtime() - uploadAt
    assertEquals(size, received)
    val saved = files.find(large)
    assertEquals(size, saved.bytes)
    val bytesBefore = (files as? GuestFiles)?.dedicatedReadBytes ?: 0L
    val dedicated = (files as? GuestFiles)?.dedicatedReplies == true
    var sent = 0L
    val downloadAt = android.os.SystemClock.elapsedRealtime()
    files.get(saved, target, folder) { sent = it }
    val downloadMs = android.os.SystemClock.elapsedRealtime() - downloadAt
    android.util.Log.i("CordiCheck", "Transfer ${files.javaClass.simpleName} bytes=$size putMs=$uploadMs getMs=$downloadMs")
    assertEquals(size, sent)
    assertArrayEquals(sourceHash.digest(), targetHash.digest())
    if (files is GuestFiles) {
        val viaPort = files.dedicatedReadBytes - bytesBefore
        assertEquals(if (dedicated) size else 0L, viaPort)
        android.util.Log.i("CordiCheck", "SHA-256 matched for $sent bytes, dedicatedReadBytes=$viaPort")
    }
    android.util.Log.i("CordiCheck", "Verified $sent bytes round trip through " + files.javaClass.simpleName)
}
