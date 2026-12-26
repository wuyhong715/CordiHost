package io.github.cordihost

import io.github.cordihost.terminal.SharedFile
import org.junit.Assert.*
import org.junit.Test

class SharedFileTest {
    @Test
    fun singleReadableNameOnly() {
        for (name in listOf("目录 项目.tar", ".gitignore", "笔记📎.txt", "archive.zip")) {
            assertEquals(name, SharedFile(name, 1).name)
        }
        for (name in listOf("", "  ", ".", "..", ".cordi-incoming-1", "a/b", "f\\g", "\u0000", "t\ns",
            "\u202eexample", "名".repeat(55), "a".repeat(161))) {
            assertThrows(IllegalArgumentException::class.java) { SharedFile(name, 1) }
        }
        assertThrows(IllegalArgumentException::class.java) { SharedFile("project", SharedFile.MAX_BYTES + 1) }
        assertThrows(IllegalArgumentException::class.java) { SharedFile("project", -1) }
        assertEquals(0L, SharedFile("empty", 0).bytes)
    }
}
