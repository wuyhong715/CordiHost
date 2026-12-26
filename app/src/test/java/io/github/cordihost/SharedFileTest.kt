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
            "\u202eexample", "名".repeat(86), "a".repeat(256))) {
            assertThrows(IllegalArgumentException::class.java) { SharedFile(name, 1) }
        }
        assertEquals(5L shl 30, SharedFile("名".repeat(85), 5L shl 30).bytes)
        assertThrows(IllegalArgumentException::class.java) { SharedFile("folder", 1, directory = true) }
        assertThrows(IllegalArgumentException::class.java) { SharedFile("project", -1) }
        assertEquals(0L, SharedFile("empty", 0).bytes)
    }

    @Test fun nestedNamesRemainRelativeToShare() {
        assertEquals(listOf("项目", ".git", "config"), SharedFile.path("项目/.git/config"))
        assertEquals("项目/文档.md", SharedFile.join("项目", "文档.md"))
        assertTrue(SharedFile.path("", root = true).isEmpty())
        assertEquals(64, SharedFile.path(List(64) { "x" }.joinToString("/")).size)
        for (path in listOf("", "/etc", "../test", "./config", "path//test", "a/../b", "dir/",
            List(65) { "x" }.joinToString("/"), List(14) { "n".repeat(255) }.joinToString("/"))) {
            assertThrows(IllegalArgumentException::class.java) { SharedFile.path(path) }
        }
    }
}
