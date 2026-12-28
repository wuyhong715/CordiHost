package io.github.cordihost.host

import java.io.InputStream
import kotlin.concurrent.thread

/** A VM's stderr must never interrupt the length-delimited console stream.
 * Drain the pipe while it is running. Retain only a small tail for failures. */
internal class ProcessErrors(input: InputStream, name: String) {
    private val recent = StringBuilder()
    private val reader = thread(name = name, isDaemon = true) {
        runCatching {
            input.bufferedReader().use { source ->
                val block = CharArray(1024)
                while (true) {
                    val n = source.read(block)
                    if (n < 0) break
                    synchronized(recent) {
                        recent.append(block, 0, n)
                        if (recent.length > 16384) recent.delete(0, recent.length - 16384)
                    }
                }
            }
        }
    }

    fun failureDetail(vararg paths: Pair<String, String>): String {
        reader.join(800)
        var text = synchronized(recent) { recent.toString() }
        for ((path, label) in paths) text = text.replace(path, label)
        return text.trim().takeLast(4096)
    }
}
