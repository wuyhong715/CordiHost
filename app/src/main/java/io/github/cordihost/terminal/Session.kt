package io.github.cordihost.terminal

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.cordihost.avf.IVirtualMachineHost
import io.github.cordihost.host.HostState
import io.github.cordihost.host.Backend
import io.github.cordihost.host.NetworkMode
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

abstract class Session(val guest: Boolean) : Closeable {
    internal abstract val files: WorkspaceFiles?
    private val queue = Channel<ByteArray>(256)
    private val inputs = if (guest) Channel<ByteArray>(128) else null
    private val closed = AtomicBoolean()
    protected abstract val output: OutputStream
    protected abstract fun receive(consume: (Packet) -> Unit)
    protected abstract fun disconnect()

    private fun lane(data: ByteArray) =
        if (inputs != null && ConsoleCodec.interactive(data)) inputs else queue

    fun send(data: ByteArray) = lane(data).trySend(data).isSuccess
    protected open fun encode(data: ByteArray) = data
    internal open fun anotherLocalPty(): Session = error("此会话不提供本机终端")

    /** Bulk streams can suspend while the console drains. Do not block the
     * UI or the incoming console reader, which also processes flow control. */
    internal suspend fun enqueue(data: ByteArray): Boolean = try {
        withTimeoutOrNull(60000) {
            lane(data).send(data)
            true
        } == true
    } catch (_: ClosedSendChannelException) {
        false
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        false
    }
    fun keys(bytes: ByteArray): Boolean {
        for (offset in bytes.indices step ConsoleCodec.MAX_CHUNK) {
            val count = minOf(ConsoleCodec.MAX_CHUNK, bytes.size - offset)
            val data = if (guest) ConsoleCodec.guest("IN", bytes.copyOfRange(offset, offset + count))
                else ConsoleCodec.local(bytes, offset, count)
            if (!send(data)) return false
        }
        return true
    }

    suspend fun run(consume: (Packet) -> Unit) = withContext(Dispatchers.IO) {
        coroutineScope {
            val writer = launch {
                try {
                    val buffered = output.buffered(64 * 1024)
                    // select is biased. Reserve room for keyboard, mouse and
                    // frame requests even if a download saturates the queue.
                    // Every eighth input lets pending bulk traffic run first.
                    var burst = 0
                    var bulkWrites = 0
                    while (true) {
                        val preferBulk = burst >= 8
                        val bytes = if (inputs == null) queue.receive() else select {
                            if (preferBulk) queue.onReceive { burst = 0; it }
                            inputs.onReceive { burst = minOf(burst + 1, 8); it }
                            if (!preferBulk) queue.onReceive { burst = 0; it }
                        }
                        buffered.write(encode(bytes))
                        val immediate = ConsoleCodec.interactive(bytes) || bytes.size < 4096
                        if (immediate || ++bulkWrites >= 4) {
                            buffered.flush()
                            bulkWrites = 0
                        }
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
            inputs?.cancel()
            queue.cancel()
            disconnect()
        }
    }
}

abstract class LinuxSession : Session(true) {
    @Volatile private var binary = false
    private var offered: WireMode? = null
    protected open fun openDisplay(consume: (Packet) -> Unit): Boolean = false
    protected open fun openReplies(consume: (Packet) -> Unit): Boolean = false
    protected open val smallConsoleReads: Boolean = false
    final override fun encode(data: ByteArray) = if (binary) ConsoleCodec.hvc(data) else ConsoleCodec.legacy(data)

    @Volatile internal final override var files: GuestFiles? = null
        private set
    protected fun readConsole(input: java.io.InputStream, consume: (Packet) -> Unit) = ConsoleCodec.read(input) { packet ->
        when (packet.type) {
            "CAPS" -> {
                val caps = packet.text().split(' ')
                if (files == null && ("share-v1" in caps || "share-v2" in caps)) {
                    files = GuestFiles("share-v2" in caps, ::send, ::enqueue, "upload-zlib-v1" in caps, smallConsoleReads)
                }
                if (offered == null && "wire-v2e" in caps) {
                    val share = files
                    val mode = WireMode(
                        "display-port-v1" in caps && openDisplay(consume),
                        share != null && "reply-port-v1" in caps && openReplies { share.receive(it, dedicated = true) }
                    )
                    offered = mode
                    send(ConsoleCodec.guest("WIRE", mode.option.toByteArray()))
                }
                consume(packet)
            }
            "WIREOK" -> {
                val available = offered ?: return@read
                val mode = WireMode.parse(packet.text()) ?: return@read
                if (mode.display && !available.display || mode.files && !available.files) return@read
                offered = mode
                binary = true
                files?.dedicatedReplies = mode.files
                consume(packet)
            }
            "FOK", "FERR" -> files?.receive(packet)
            else -> consume(packet)
        }
    }

}

class GuestSession(context: Context, service: IVirtualMachineHost, instance: String, state: HostState) : LinuxSession() {
    private val connection: ParcelFileDescriptor
    private val input: ParcelFileDescriptor.AutoCloseInputStream
    override val output: OutputStream

    init {
        val local = start(service, context, instance, state)
        connection = local
        input = ParcelFileDescriptor.AutoCloseInputStream(local)
        output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(local.fileDescriptor))
    }

    private fun start(service: IVirtualMachineHost, context: Context, instance: String,
                      state: HostState): ParcelFileDescriptor {
        fun open(gfxstream: Boolean): ParcelFileDescriptor {
            val (local, peer) = ParcelFileDescriptor.createSocketPair()
            try {
                peer.use {
                    if (gfxstream) {
                        val metrics = context.resources.displayMetrics
                        service.startGfxstream(instance, state.memory, state.diskGiB, state.cpuCount,
                            state.networkMode == NetworkMode.INTERNET, metrics.widthPixels,
                            metrics.heightPixels, metrics.densityDpi, 60, it)
                    } else if (state.backend == Backend.PROTECTED) {
                        service.startProtected(instance, state.memory, state.diskGiB, state.cpuCount,
                            state.networkMode == NetworkMode.INTERNET, it)
                    } else {
                        service.start(instance, state.memory, state.diskGiB, state.cpuCount,
                            state.networkMode == NetworkMode.INTERNET, it)
                    }
                }
                return local
            } catch (e: Exception) {
                local.close()
                throw e
            }
        }
        val useGfxstream = state.avfGfxstream && state.backend == Backend.AVF
        return try {
            open(useGfxstream)
        } catch (gfxFailure: Exception) {
            if (!useGfxstream) throw gfxFailure
            // Devices without the hidden framework gfxstream classes can still
            // use the established vm.json AVF path in the same session.
            open(false)
        }
    }

    override fun receive(consume: (Packet) -> Unit) = readConsole(input, consume)

    override fun disconnect() {
        files?.close()
        runCatching { Os.shutdown(connection.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { output.close() }
        runCatching { input.close() }
    }
}

/** Prepare shared tools, CA store and environment once per workspace.
 * Opening another PTY must not rewrite links or certificates in active use. */
private class LocalEnvironment(context: Context, socketName: String) {
    val files: WorkspaceFiles
    val shellName: String
    val command: ProcessBuilder

    init {
        val home = File(context.filesDir, "home").apply { mkdirs() }
        files = LocalFiles(home)
        val prefix = File(context.filesDir, "usr").apply { mkdirs() }
        val bin = File(prefix, "bin").apply { mkdirs() }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val pty = File(native, "libcordipty.so")
        val toolbox = File(native, "libbusybox.so")
        check(pty.canExecute()) { "当前安装包缺少对应架构的 PTY" }
        val available = applets(pty, toolbox, native)
        val busybox = "ash" in available
        shellName = if (busybox) "BusyBox" else "Android Shell"
        val executable = if (busybox) toolbox.path else "/system/bin/sh"
        fun linkTool(name: String, target: File) {
            if (!target.canExecute()) return
            val link = File(bin, name)
            if (runCatching { Os.readlink(link.path) }.getOrNull() == target.path) return
            if (Files.isSymbolicLink(link.toPath())) Files.delete(link.toPath())
            if (!link.exists()) Os.symlink(target.path, link.path)
        }
        if (busybox) {
            for (name in APPLETS.split(' ')) {
                if (name == "busybox" || name in available) linkTool(name, toolbox)
            }
        }
        for (name in listOf("git", "git-upload-pack", "git-receive-pack", "git-upload-archive")) {
            linkTool(name, File(native, "libcordigit.so"))
        }
        linkTool("git-remote-https", File(native, "libcordigitremote.so"))
        linkTool("curl", File(native, "libcordicurl.so"))
        linkTool("rg", File(native, "libcordirg.so"))
        linkTool("cordi", File(native, "libcordicli.so"))
        val templates = File(prefix, "share/git-core/templates").apply { mkdirs() }
        // The upstream paths belong to Termux. Use the APK's CA bundle and
        // our own exec directory without reading another app's files.
        val ca = File(context.filesDir, "terminal-ca.pem")
        val temporary = File.createTempFile("ca-", ".pem", context.filesDir)
        try {
            context.assets.open("terminal/ca.pem").use { input ->
                temporary.outputStream().use { input.copyTo(it) }
            }
            Os.rename(temporary.path, ca.path)
        } finally {
            temporary.delete()
        }
        val builder = ProcessBuilder(pty.path, executable).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            put("HOME", home.path)
            put("CORDI_SOCKET", "@$socketName")
            put("PREFIX", prefix.path)
            put("USER", "cordi")
            put("PATH", "${home.path}/bin:${bin.path}:/system/bin")
            put("LD_LIBRARY_PATH", native.path)
            put("GIT_EXEC_PATH", bin.path)
            put("GIT_TEMPLATE_DIR", templates.path)
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_SSL_CAINFO", ca.path)
            put("CURL_CA_BUNDLE", ca.path)
            put("SSL_CERT_FILE", ca.path)
            put("TERM", "xterm-256color")
            put("TMPDIR", context.cacheDir.path)
            put("LANG", "C.UTF-8")
            put("SHELL", if (busybox) File(bin, "ash").path else "/system/bin/sh")
            put("PS1", "cordi $ ")
            put("ANDROID_ROOT", "/system")
            put("ANDROID_DATA", "/data")
        }
        command = builder
    }

    private companion object {
        // These executables are read-only APK contents. Cache only a
        // successful probe in this process. HOME links and the trust bundle
        // are writable, so every new workspace must still prepare them.
        private var installed: Pair<File, Set<String>>? = null

        @Synchronized private fun applets(pty: File, toolbox: File, native: File): Set<String> {
            installed?.let { (directory, names) -> if (directory == native) return names }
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
            if ("ash" in available) installed = native to available
            return available
        }

        const val APPLETS = "busybox ash sh awk basename bc bzip2 bunzip2 cal cat chmod clear cmp " +
            "cp cut date dd df diff dirname du echo env expand expr false find fold grep gzip gunzip head " +
            "hexdump id less ln ls md5sum mkdir mktemp more mv od paste patch printf ps pwd readlink realpath " +
            "rm rmdir sed seq sha1sum sha256sum sleep sort stat strings stty tail tar tee test time " +
            "timeout top touch tr true tty uname uniq unzip vi wc which whoami xargs xz xzcat yes zcat"
    }
}

class LocalSession private constructor(private val workspace: LocalEnvironment) : Session(false) {
    constructor(context: Context, socketName: String) : this(LocalEnvironment(context, socketName))

    internal override val files: WorkspaceFiles = workspace.files
    private val process = workspace.command.start()
    override val output: OutputStream get() = process.outputStream
    internal override fun anotherLocalPty(): Session = LocalSession(workspace)

    override fun receive(consume: (Packet) -> Unit) {
        val buf = ByteArray(16384)
        var opened = false
        process.inputStream.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (!opened) {
                    consume(Packet("LOCAL", workspace.shellName.toByteArray()))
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

}
