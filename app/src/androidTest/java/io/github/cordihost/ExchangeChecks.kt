package io.github.cordihost

import io.github.cordihost.terminal.WorkspaceFiles
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*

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
}
