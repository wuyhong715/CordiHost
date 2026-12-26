package io.github.cordihost.terminal

import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

internal data class SharedFile(val name: String, val bytes: Long) {
    init {
        checkName(name)
        require(bytes in 0..MAX_BYTES) { "仅支持 32 MiB 以内的文件" }
    }

    companion object {
        const val MAX_BYTES = 32L * 1024 * 1024
        const val MAX_ITEMS = 32
        const val TEMP_PREFIX = ".cordi-incoming-"
        private val invalid = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}/\\]""")

        fun checkName(name: String) {
            require(name.isNotBlank() && name != "." && name != ".." && !name.startsWith(TEMP_PREFIX) &&
                !invalid.containsMatchIn(name) && name.toByteArray().size <= 160) { "文件名无效或过长" }
        }
    }
}

/** No absolute path, URI or Android file descriptor crosses the console. */
internal interface WorkspaceFiles {
    suspend fun list(): List<SharedFile>
    suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit)
    suspend fun get(file: SharedFile, output: OutputStream, progress: (Long) -> Unit)
}

private suspend fun stream(
    input: InputStream,
    blockSize: Int,
    progress: (Long) -> Unit,
    write: suspend (ByteArray, Int) -> Unit
): Long {
    val data = ByteArray(blockSize)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(data)
        if (n < 0) return total
        check(n > 0) { "无法读取文件" }
        total += n
        check(total <= SharedFile.MAX_BYTES) { "文件超过 32 MiB" }
        write(data, n)
        progress(total)
    }
}

internal class LocalFiles(home: File) : WorkspaceFiles {
    private val directory = File(home, "Share").apply { mkdir() }

    private fun checkDirectory() {
        val stat = Os.lstat(directory.path)
        check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid()) { "共享目录不可用" }
    }

    private fun allowed(info: StructStat) = OsConstants.S_ISREG(info.st_mode) &&
        info.st_uid == Process.myUid() && info.st_nlink == 1L && info.st_size in 0..SharedFile.MAX_BYTES

    override suspend fun list(): List<SharedFile> {
        checkDirectory()
        return requireNotNull(directory.listFiles()) { "无法读取共享目录" }.mapNotNull { path ->
            runCatching {
                val info = Os.lstat(path.path)
                if (allowed(info)) path.lastModified() to SharedFile(path.name, info.st_size) else null
            }.getOrNull()
        }.sortedByDescending { it.first }.take(SharedFile.MAX_ITEMS).map { it.second }
    }

    override suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit) {
        SharedFile.checkName(name)
        checkDirectory()
        val dest = File(directory, name)
        check(!dest.exists()) { "存在同名文件，请先重命名" }
        val temporary = File.createTempFile(SharedFile.TEMP_PREFIX, ".part", directory)
        try {
            temporary.outputStream().use { output ->
                stream(input, 65536, progress) { block, count -> output.write(block, 0, count) }
                output.fd.sync()
            }
            currentCoroutineContext().ensureActive()
            checkDirectory()
            publish(temporary, dest)
        } catch (_: FileAlreadyExistsException) {
            error("存在同名文件，请先重命名")
        } finally {
            temporary.delete()
        }
    }

    // Android disallows hard links in the app sandbox. CREATE_NEW is exclusive
    // even if a terminal process created this destination during the import.
    private suspend fun publish(temporary: File, dest: File) {
        var created: StructStat? = null
        try {
            Files.newOutputStream(dest.toPath(), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW).use { out ->
                created = Os.lstat(dest.path)
                temporary.inputStream().use { input ->
                    stream(input, 65536, {}) { block, n -> out.write(block, 0, n) }
                }
            }
        } catch (error: Exception) {
            created?.let { original ->
                runCatching {
                    val current = Os.lstat(dest.path)
                    if (current.st_dev == original.st_dev && current.st_ino == original.st_ino) {
                        Files.delete(dest.toPath())
                    }
                }
            }
            throw error
        }
    }

    override suspend fun get(file: SharedFile, output: OutputStream, progress: (Long) -> Unit) {
        checkDirectory()
        val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        val fd = Os.open(File(directory, file.name).path, flags, 0)
        try {
            val info = Os.fstat(fd)
            check(allowed(info) && info.st_size == file.bytes) { "文件已更改，请刷新" }
            val size = FileInputStream(fd).use { input ->
                stream(input, 65536, progress) { block, count -> output.write(block, 0, count) }
            }
            check(size == file.bytes) { "文件已更改，请重试" }
        } finally {
            Os.close(fd)
        }
    }
}

internal class GuestFiles(private val send: (ByteArray) -> Boolean) : WorkspaceFiles {
    private class Request(val id: Int, val result: CompletableDeferred<Packet> = CompletableDeferred())
    private val pending = AtomicReference<Request?>()
    private val sequential = Mutex()
    private var counter = 0

    fun receive(packet: Packet) {
        val request = pending.get() ?: return
        if (packet.body.size < 4 || ByteBuffer.wrap(packet.body).int != request.id) return
        request.result.complete(packet)
    }

    fun close() {
        pending.getAndSet(null)?.result?.completeExceptionally(IOException("虚拟机已断开"))
    }

    private suspend fun ask(kind: String, data: ByteArray = byteArrayOf()): ByteArray {
        val request = Request(++counter)
        val payload = ByteBuffer.allocate(4 + data.size).putInt(request.id).put(data).array()
        check(pending.compareAndSet(null, request))
        try {
            check(send(ConsoleCodec.guest(kind, payload))) { "终端繁忙，请重试" }
            val reply = withTimeoutOrNull(20000) { request.result.await() } ?: error("来宾文件传输超时")
            val value = reply.body.copyOfRange(4, reply.body.size)
            if (reply.type == "FERR") error(String(value).take(120))
            return value
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    private suspend fun transaction(action: suspend () -> Unit) = sequential.withLock {
        try {
            action()
        } catch (failure: Exception) {
            send(ConsoleCodec.guest("FCANCEL", ByteArray(4)))
            throw failure
        }
    }

    override suspend fun list(): List<SharedFile> = sequential.withLock {
        val entries = JSONArray(String(ask("FLIST")))
        require(entries.length() <= SharedFile.MAX_ITEMS)
        List(entries.length()) {
            val entry = entries.getJSONArray(it)
            SharedFile(entry.getString(0), entry.getLong(1))
        }
    }

    override suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit) = transaction {
        SharedFile.checkName(name)
        ask("FPUT", name.toByteArray())
        stream(input, ConsoleCodec.MAX_CHUNK - 4, progress) { block, count ->
            ask("FWRITE", if (block.size == count) block else block.copyOf(count))
        }
        currentCoroutineContext().ensureActive()
        ask("FSAVE")
    }

    override suspend fun get(file: SharedFile, output: OutputStream, progress: (Long) -> Unit) = transaction {
        ask("FGET", file.name.toByteArray())
        var count = 0L
        while (true) {
            val block = ask("FNEXT")
            if (block.isEmpty()) break
            count += block.size
            check(count <= file.bytes) { "文件已更改，请刷新" }
            output.write(block)
            progress(count)
        }
        check(count == file.bytes) { "文件已更改，请刷新" }
    }
}
