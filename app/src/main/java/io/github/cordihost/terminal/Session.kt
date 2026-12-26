package io.github.cordihost.terminal

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.cordihost.avf.IVirtualMachineHost
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

abstract class Session(val guest: Boolean) : Closeable {
    private val queue = Channel<ByteArray>(256)
    private val closed = AtomicBoolean()
    protected abstract val output: OutputStream
    protected abstract fun receive(consume: (Packet) -> Unit)
    protected abstract fun disconnect()

    fun send(data: ByteArray) = queue.trySend(data).isSuccess
    fun keys(bytes: ByteArray): Boolean {
        for (offset in bytes.indices step ConsoleCodec.MAX_CHUNK) {
            val data = bytes.copyOfRange(offset, minOf(offset + ConsoleCodec.MAX_CHUNK, bytes.size))
            if (!send(if (guest) ConsoleCodec.guest("IN", data) else ConsoleCodec.local(data))) return false
        }
        return true
    }

    suspend fun run(consume: (Packet) -> Unit) = withContext(Dispatchers.IO) {
        coroutineScope {
            val writer = launch {
                try {
                    for (bytes in queue) {
                        output.write(bytes)
                        output.flush()
                    }
                } catch (_: java.io.IOException) {
                    close()
                }
            }
            try {
                receive(consume)
            } finally {
                close()
                writer.cancel()
            }
        }
    }

    final override fun close() {
        if (closed.compareAndSet(false, true)) {
            queue.close()
            disconnect()
        }
    }
}

class GuestSession(service: IVirtualMachineHost, instance: String, memoryMiB: Int) : Session(true) {
    private val connection: ParcelFileDescriptor
    private val input: ParcelFileDescriptor.AutoCloseInputStream
    override val output: OutputStream

    init {
        val (local, peer) = ParcelFileDescriptor.createSocketPair()
        try {
            peer.use { service.start(instance, memoryMiB, it) }
            connection = local
            input = ParcelFileDescriptor.AutoCloseInputStream(local)
            output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(local.fileDescriptor))
        } catch (e: Exception) {
            local.close()
            throw e
        }
    }

    override fun receive(consume: (Packet) -> Unit) = ConsoleCodec.read(input, consume)

    override fun disconnect() {
        runCatching { Os.shutdown(connection.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { output.close() }
        runCatching { input.close() }
    }
}

class LocalSession(context: Context) : Session(false) {
    private val process: Process
    private val shellName: String
    override val output: OutputStream get() = process.outputStream

    init {
        val home = File(context.filesDir, "home").apply { mkdirs() }
        val prefix = File(context.filesDir, "usr").apply { mkdirs() }
        val bin = File(prefix, "bin").apply { mkdirs() }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val pty = File(native, "libcordipty.so")
        val toolbox = File(native, "libbusybox.so")
        check(pty.canExecute()) { "当前安装包缺少对应架构的 PTY" }
        val available = runCatching {
            val probe = ProcessBuilder(pty.path, toolbox.path, "--list").apply {
                environment()["LD_LIBRARY_PATH"] = native.path
            }.start()
            try {
                if (!probe.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) || probe.exitValue() != 0) emptySet()
                else probe.inputStream.bufferedReader().use { it.readLines().toSet() }
            } finally {
                if (probe.isAlive) probe.destroyForcibly()
            }
        }.getOrDefault(emptySet())
        val busybox = "ash" in available
        shellName = if (busybox) "BusyBox" else "Android Shell"
        val executable = if (busybox) toolbox.path else "/system/bin/sh"
        for (name in APPLETS.split(' ')) {
            if (!busybox || name != "busybox" && name !in available) continue
            val link = File(bin, name)
            if (runCatching { Os.readlink(link.path) }.getOrNull() == toolbox.path) continue
            if (java.nio.file.Files.isSymbolicLink(link.toPath())) java.nio.file.Files.delete(link.toPath())
            if (!link.exists()) Os.symlink(toolbox.path, link.path)
        }
        val builder = ProcessBuilder(pty.path, executable).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("HOME", home.path)
            put("PREFIX", prefix.path)
            put("USER", "cordi")
            val paths = if (busybox) "${bin.path}:/system/bin" else "/system/bin"
            put("PATH", "${home.path}/bin:$paths")
            if (busybox) put("LD_LIBRARY_PATH", native.path)
            put("TERM", "xterm-256color")
            put("TMPDIR", context.cacheDir.path)
            put("LANG", "C.UTF-8")
            put("SHELL", if (busybox) File(bin, "ash").path else "/system/bin/sh")
            put("PS1", "cordi · \\w $ ")
            put("ANDROID_ROOT", "/system")
            put("ANDROID_DATA", "/data")
        }
        process = builder.start()
    }

    override fun receive(consume: (Packet) -> Unit) {
        val buf = ByteArray(16384)
        var opened = false
        process.inputStream.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (!opened) {
                    consume(Packet("LOCAL", shellName.toByteArray()))
                    opened = true
                }
                consume(Packet("OUT", buf.copyOf(n)))
            }
        }
        val code = process.waitFor()
        if (!opened) error("原生终端未能启动 · $code")
    }

    override fun disconnect() {
        process.destroy()
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
    }

    private companion object {
        const val APPLETS = "busybox ash sh awk basename bc bzip2 bunzip2 cal cat chmod clear cmp " +
            "cp cut date dd df diff dirname du echo env expand expr false find fold grep gzip gunzip head " +
            "hexdump id less ln ls md5sum mkdir mktemp more mv od paste patch printf ps pwd readlink realpath " +
            "rm rmdir sed seq sha1sum sha256sum sleep sort stat strings stty tail tar tee test time " +
            "timeout top touch tr true tty uname uniq unzip vi wc which whoami xargs xz xzcat yes zcat"
    }
}
