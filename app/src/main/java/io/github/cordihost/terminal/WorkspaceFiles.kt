package io.github.cordihost.terminal

import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

internal data class SharedFile(val name: String, val bytes: Long, val directory: Boolean = false) {
    init {
        checkName(name)
        require(bytes >= 0 && (!directory || bytes == 0L)) { "文件长度异常" }
    }

    companion object {
        const val PAGE = 64
        const val LEGACY_LIMIT = 32L * 1024 * 1024
        private val invalid = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}/\\]""")

        fun checkName(name: String) {
            require(name.isNotBlank() && name != "." && name != ".." && !name.startsWith(".cordi-incoming-") &&
                !invalid.containsMatchIn(name) && name.toByteArray().size <= 255) { "文件名无效或过长" }
        }

        fun path(value: String, root: Boolean = false): List<String> {
            if (root && value.isEmpty()) return emptyList()
            require(value.isNotEmpty() && value.toByteArray().size <= 3072) { "路径无效或过长" }
            val parts = value.split('/')
            require(parts.size <= 64) { "目录层级过深" }
            parts.forEach(::checkName)
            return parts
        }

        fun join(parent: String, name: String): String {
            checkName(name)
            return (if (parent.isEmpty()) name else "$parent/$name").also { path(it) }
        }
    }
}

/** A document provider can finish early without reporting an I/O error.
 * Check a known length before the workspace publishes the incoming file. */
internal fun InputStream.checkLength(expected: Long?): InputStream {
    val expectedBytes = expected ?: return this
    require(expectedBytes >= 0)
    return object : FilterInputStream(this) {
        private var remaining = expectedBytes
        private fun received(count: Int) {
            if (count >= 0) remaining -= count.toLong()
            check(remaining >= 0 && (count >= 0 || remaining == 0L)) { "源文件大小已变化或未读完，请重试" }
        }
        override fun read(): Int = super.read().also { received(if (it == -1) -1 else 1) }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also(::received)
    }
}

/** All paths are relative to Share. Neither a document URI nor an Android
 * descriptor crosses the console. A page is bounded even for large folders. */
internal interface WorkspaceFiles {
    val modern: Boolean get() = true
    suspend fun list(folder: String = "", after: String = ""): List<SharedFile>
    suspend fun mkdir(path: String)
    suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit)
    suspend fun get(file: SharedFile, output: OutputStream, folder: String = "", progress: (Long) -> Unit)

    suspend fun find(path: String): SharedFile {
        val parts = SharedFile.path(path)
        val parent = path.substringBeforeLast('/', "")
        var after = ""
        do {
            val page = list(parent, after)
            page.find { it.name == parts.last() }?.let { return it }
            if (page.size < SharedFile.PAGE || page.last().name == after) break
            after = page.last().name
        } while (true)
        error("共享目录中未找到文件")
    }
}

internal suspend fun copyStream(
    input: InputStream, output: OutputStream, progress: (Long) -> Unit = {}
): Long {
    val buffer = ByteArray(ConsoleCodec.BULK)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val n = input.read(buffer)
        if (n < 0) return total
        check(n > 0) { "文件读取中断" }
        output.write(buffer, 0, n)
        total += n
        progress(total)
    }
}

internal class LocalFiles(home: File) : WorkspaceFiles {
    private val directory = File(home, "Share").apply { mkdir() }

    private fun checkDirectory(file: File) {
        val stat = Os.lstat(file.path)
        check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid()) { "共享目录不可用" }
    }

    private fun folder(path: String): File {
        var current = directory
        checkDirectory(current)
        for (part in SharedFile.path(path, root = true)) {
            current = File(current, part)
            checkDirectory(current)
        }
        return current
    }

    private fun target(path: String): File {
        SharedFile.path(path)
        return File(folder(path.substringBeforeLast('/', "")), path.substringAfterLast('/'))
    }

    private fun allowed(info: StructStat) = OsConstants.S_ISREG(info.st_mode) &&
        info.st_uid == Process.myUid() && info.st_nlink == 1L && info.st_size >= 0

    override suspend fun list(folder: String, after: String): List<SharedFile> {
        val parent = folder(folder)
        val page = sortedMapOf<String, SharedFile>()
        val task = currentCoroutineContext()
        Files.newDirectoryStream(parent.toPath()).use { paths ->
            for (path in paths) {
                task.ensureActive()
                val name = path.fileName.toString()
                if (name <= after || page.size == SharedFile.PAGE && name >= page.lastKey()) continue
                val item = runCatching {
                    val info = Os.lstat(path.toString())
                    when {
                        allowed(info) -> SharedFile(name, info.st_size)
                        OsConstants.S_ISDIR(info.st_mode) && info.st_uid == Process.myUid() -> SharedFile(name, 0, true)
                        else -> null
                    }
                }.getOrNull() ?: continue
                page[name] = item
                if (page.size > SharedFile.PAGE) page.remove(page.lastKey())
            }
        }
        return page.values.toList()
    }

    override suspend fun mkdir(path: String) {
        check(target(path).mkdir()) { "无法创建目录，可能已存在同名文件" }
    }

    // Exclusive create avoids a second full copy and never overwrites a
    // competing file. Only remove our own partial inode on failure.
    override suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit) {
        val dest = target(name)
        var created: StructStat? = null
        try {
            Files.newOutputStream(dest.toPath(), StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW).use { out ->
                created = Os.lstat(dest.path)
                copyStream(input, out, progress)
                currentCoroutineContext().ensureActive()
            }
        } catch (_: FileAlreadyExistsException) {
            error("存在同名文件，请先重命名")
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

    override suspend fun get(file: SharedFile, output: OutputStream, folder: String, progress: (Long) -> Unit) {
        require(!file.directory)
        val source = target(SharedFile.join(folder, file.name))
        val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        val fd = Os.open(source.path, flags, 0)
        try {
            val info = Os.fstat(fd)
            check(allowed(info) && info.st_size == file.bytes) { "文件已更改，请刷新" }
            val size = FileInputStream(fd).use { input -> copyStream(input, output, progress) }
            check(size == file.bytes) { "文件已更改，请重试" }
        } finally {
            Os.close(fd)
        }
    }
}

internal class GuestFiles(
    override val modern: Boolean, private val send: (ByteArray) -> Boolean,
    private val enqueue: suspend (ByteArray) -> Boolean, private val zlib: Boolean = false,
    private val smallConsoleReads: Boolean = false
) : WorkspaceFiles {
    private class Request(val id: Int, val kind: String, val result: CompletableDeferred<Packet> = CompletableDeferred())
    private val pending = ConcurrentHashMap<Int, Request>()
    private val closed = AtomicBoolean()
    private val sequential = Mutex()
    private var counter = 0
    @Volatile var dedicatedReplies = false
    @Volatile var dedicatedReadBytes = 0L
        private set

    fun receive(packet: Packet, dedicated: Boolean = false) {
        if (packet.body.size !in 4..(ConsoleCodec.BULK + 4)) return
        val request = pending[ByteBuffer.wrap(packet.body).int] ?: return
        if (request.result.complete(packet) && dedicated && (request.kind == "FREAD" || request.kind == "FNEXT")) {
            // One port reader owns this count. Exclude ids, metadata and upload acknowledgements.
            dedicatedReadBytes += packet.body.size - 4
        }
    }

    fun close() {
        closed.set(true)
        pending.values.forEach { it.result.completeExceptionally(IOException("虚拟机已断开")) }
        pending.clear()
    }

    private suspend fun request(kind: String, data: ByteArray = byteArrayOf()) = request(kind) { id ->
        ConsoleCodec.guest(kind, ByteBuffer.allocate(4 + data.size).putInt(id).put(data).array())
    }

    private suspend fun request(kind: String, build: (Int) -> ByteArray): Request {
        val request = Request(++counter, kind)
        val message = build(request.id)
        pending[request.id] = request
        check(!closed.get() && enqueue(message)) { "终端繁忙或虚拟机已断开" }
        return request
    }

    private suspend fun reply(request: Request): ByteArray {
        val reply = withTimeoutOrNull(60000) { request.result.await() } ?: error("来宾文件传输超时（${request.kind}）")
        pending.remove(request.id)
        if (reply.type == "FERR") error(reply.body.decodeToString(4).take(120))
        return reply.body
    }

    private suspend fun await(request: Request): ByteArray {
        val data = reply(request)
        return data.copyOfRange(4, data.size)
    }

    private suspend fun ask(kind: String, data: ByteArray = byteArrayOf()) = await(request(kind, data))

    private suspend fun <T> transaction(action: suspend () -> T): T = sequential.withLock {
        try {
            action()
        } catch (failure: Exception) {
            send(ConsoleCodec.guest("FCANCEL", ByteArray(4)))
            throw failure
        } finally {
            pending.clear()
        }
    }

    override suspend fun list(folder: String, after: String): List<SharedFile> = transaction {
        SharedFile.path(folder, root = true)
        if (after.isNotEmpty()) SharedFile.checkName(after)
        val entries = if (modern) {
            JSONArray(String(ask("FPAGE", JSONArray().put(folder).put(after).toString().toByteArray())))
        } else {
            require(folder.isEmpty() && after.isEmpty())
            JSONArray(String(ask("FLIST")))
        }
        require(entries.length() <= SharedFile.PAGE)
        List(entries.length()) {
            val entry = entries.getJSONArray(it)
            val size = entry.getLong(1)
            SharedFile(entry.getString(0), if (size == -1L) 0 else size, size == -1L)
        }
    }

    override suspend fun mkdir(path: String) = transaction {
        check(modern) { "旧版来宾没有目录接口" }
        SharedFile.path(path)
        ask("FMKDIR", path.toByteArray())
        Unit
    }

    override suspend fun put(name: String, input: InputStream, progress: (Long) -> Unit) {
        upload(name, input, true, progress)
    }

    internal suspend fun upload(
        name: String, input: InputStream, compress: Boolean, progress: (Long) -> Unit
    ): UploadStats = transaction {
        UploadBlocks(modern && zlib && compress).use { blocks ->
            writeFile(name, input, blocks, progress)
            blocks.stats()
        }
    }

    private suspend fun writeFile(
        name: String, input: InputStream, blocks: UploadBlocks, progress: (Long) -> Unit
    ) {
        SharedFile.path(name)
        ask("FPUT", name.toByteArray())
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(if (modern) ConsoleCodec.BULK else ConsoleCodec.MAX_CHUNK - 4)
        val outstanding = ArrayDeque<Pair<Request, Int>>()
        var completed = 0L
        var eof = false
        while (!eof || outstanding.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            while (!eof && outstanding.size < (if (modern) 4 else 1)) {
                val n = input.read(block)
                if (n < 0) {
                    eof = true
                    break
                }
                check(n > 0)
                if (!modern) check(completed + n <= SharedFile.LEGACY_LIMIT) { "旧版来宾限制为 32 MiB" }
                digest.update(block, 0, n)
                outstanding.addLast(request("FWRITE") { blocks.packet(it, block, n) } to n)
            }
            if (outstanding.isNotEmpty()) {
                val (ack, n) = outstanding.removeFirst()
                await(ack)
                completed += n
                progress(completed)
            }
        }
        currentCoroutineContext().ensureActive()
        ask("FSAVE", if (modern) digest.digest() else byteArrayOf())
    }

    override suspend fun get(file: SharedFile, output: OutputStream, folder: String, progress: (Long) -> Unit) = transaction {
        require(!file.directory)
        ask("FGET", SharedFile.join(folder, file.name).toByteArray())
        var count = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val outstanding = ArrayDeque<Request>()
        // Old QEMU disks share non-blocking virtconsole output with the
        // terminal. Bound bursts there. Keep the modern end-to-end digest.
        val bulk = modern && (!smallConsoleReads || dedicatedReplies)
        val chunk = if (bulk) ConsoleCodec.BULK else ConsoleCodec.MAX_CHUNK - 4
        val window = if (bulk) 4 else if (modern) 2 else 1
        while (count < file.bytes) {
            currentCoroutineContext().ensureActive()
            while (outstanding.size < window && file.bytes - count > outstanding.size.toLong() * chunk) {
                outstanding.addLast(request(if (bulk) "FREAD" else "FNEXT"))
            }
            val block = reply(outstanding.removeFirst())
            val length = block.size - 4
            check(length in 1..chunk && length <= file.bytes - count) { "文件已更改，请刷新" }
            count += length
            digest.update(block, 4, length)
            output.write(block, 4, length)
            progress(count)
        }
        if (modern) {
            check(digest.digest().contentEquals(ask("FHASH"))) { "传输校验失败" }
        } else check(ask("FNEXT").isEmpty()) { "文件已更改，请刷新" }
    }
}
