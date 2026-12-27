package io.github.cordihost.terminal

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import io.github.cordihost.avf.GuestImage
import io.github.cordihost.avf.GuestStore
import io.github.cordihost.host.HostState
import io.github.cordihost.host.NetworkMode
import io.github.cordihost.host.ProcessErrors
import io.github.cordihost.host.RuntimePolicy
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

private fun validSocket(file: File) =
    file.isAbsolute && file.path.toByteArray().size <= 107 && ',' !in file.path && '\u0000' !in file.path

/** Fixed hardware and transport. Only the console relay provides networking.
 * The VM has no host filesystem share, network listener, monitor or KVM access. */
internal fun softwareCommand(
    native: File, root: File, firmware: File, params: String, state: HostState,
    frames: File? = null, replies: File? = null, enableVirtioGpu: Boolean = false
): List<String> {
    require(state.software && state.memory in RuntimePolicy.memoryChoices)
    require(state.processorCount in 1..4 && ',' !in root.path && "console=hvc0" in params)
    require(frames == null || frames != replies)
    fun port(id: String, path: File?): List<String> {
        if (path == null) return emptyList()
        // No TCP port, host directory mount, or access by another app.
        require(validSocket(path))
        return listOf("-chardev", "socket,id=$id,path=${path.path},server=on,wait=off",
            "-device", "virtserialport,chardev=$id,name=io.github.cordihost.$id")
    }
    val devices = mutableListOf("virtio-blk-pci,drive=root")
    // Keep the stable software desktop as the default.  The virtio-gpu device
    // is an explicit experiment because some Termux headless QEMU builds do
    // not enumerate the dedicated frames virtserialport when both devices are
    // present.  Callers that can tolerate that compatibility boundary can opt
    // in and still get the same DRM capability probe from the guest.
    if (enableVirtioGpu) devices += "virtio-gpu-pci"
    devices += "virtio-serial-pci"
    return listOf(
        File(native, "libcordiqemu.so").path, "-no-user-config", "-L", firmware.path,
        "-machine", "virt", "-cpu", "max", "-accel", "tcg,thread=multi,tb-size=64",
        "-smp", state.processorCount.toString(), "-m", state.memory.toString(),
        "-nodefaults", "-display", "none", "-monitor", "none", "-nic", "none",
        "-serial", "none", "-no-reboot",
        "-kernel", File(root, "kernel").path, "-initrd", File(root, "initrd").path,
        "-append", if (state.networkMode == NetworkMode.INTERNET) "$params cordihost.public=1" else params,
        "-drive", "file=" + File(root, "root.img").path + ",if=none,format=raw,id=root"
    ) + devices.flatMap { listOf("-device", it) } + listOf(
        "-chardev", "stdio,id=console,signal=off", "-device", "virtconsole,chardev=console"
    ) + port("frames", frames) + port("replies", replies)
}

private class ReceivePort(directory: File, private val name: String) {
    val path = File(directory, UUID.randomUUID().toString().replace("-", "")).takeIf(::validSocket)
    private var socket: LocalSocket? = null
    private var reader: Thread? = null
    private var closed = false

    @Synchronized fun open(read: (InputStream) -> Unit): Boolean {
        if (closed || socket != null || path == null) return false
        val peer = LocalSocket()
        return try {
            peer.connect(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
            check(peer.peerCredentials.uid == android.os.Process.myUid())
            socket = peer
            reader = thread(name = "debian-$name", isDaemon = true) {
                try {
                    peer.use { read(it.inputStream) }
                } catch (_: Exception) {
                    // Never deliver an incomplete body. The guest can revoke
                    // this port independently through WIREOK on hvc0.
                    runCatching { peer.close() }
                }
            }
            true
        } catch (_: Exception) {
            runCatching { peer.close() }
            false
        }
    }

    @Synchronized fun close() {
        closed = true
        runCatching { socket?.shutdownInput() }
        runCatching { socket?.close() }
        reader?.join(1500)
        path?.delete()
    }
}

/** Optional and explicit. Runs as a normal child of the app, without Shizuku. */
internal class SoftwareSession(
    private val context: Context, private val instance: String, private val state: HostState,
    private val enableVirtioGpu: Boolean = false
) : LinuxSession() {
    private val stopped = AtomicBoolean()
    @Volatile private var child: Process? = null
    private val temp = File(context.cacheDir, "qemu")
    private val frames = ReceivePort(temp, "display")
    private val replies = ReceivePort(temp, "replies")
    override val smallConsoleReads = true

    override fun openDisplay(consume: (Packet) -> Unit) = frames.open {
        ConsoleCodec.read(it, framesOnly = true, consume = consume)
    }

    override fun openReplies(consume: (Packet) -> Unit) = replies.open { ConsoleCodec.readReplies(it, consume) }

    override val output: OutputStream
        get() = child?.outputStream ?: throw IOException("软件虚拟机尚未就绪")

    override fun receive(consume: (Packet) -> Unit) {
        val native = File(context.applicationInfo.nativeLibraryDir)
        check(File(native, "libcordiqemu.so").canExecute()) { "此安装包不含对应架构的软件虚拟机" }
        val store = GuestStore(context, instance, context.noBackupFilesDir)
        val config = store.prepare(state.memory, state.volumeGiB, state.networkMode == NetworkMode.INTERNET) {
            check(!stopped.get()) { "已取消部署" }
            consume(Packet("PREP", it.toByteArray()))
        }
        if (stopped.get()) return
        val root = checkNotNull(config.parentFile)
        val firmware = File(temp, "firmware").apply { mkdirs() }
        val image = context.assets.open("guest/manifest.json").bufferedReader().use { GuestImage.parse(it.readText()) }
        val builder = ProcessBuilder(softwareCommand(
            native, root, firmware, image.params, state, frames.path, replies.path, enableVirtioGpu
        ))
            .directory(root)
        builder.environment().apply {
            clear()
            put("LD_LIBRARY_PATH", native.path)
            put("HOME", temp.path)
            put("TMPDIR", temp.path)
            put("XDG_CACHE_HOME", temp.path)
            put("GSETTINGS_BACKEND", "memory")
            put("GIO_USE_VFS", "local")
            put("PATH", "/system/bin")
            put("LANG", "C.UTF-8")
            put("ANDROID_ROOT", "/system")
            put("ANDROID_DATA", "/data")
        }
        consume(Packet("BOOT", byteArrayOf()))
        // Only the child and its TCG workers should inherit this lower CPU
        // priority. Never renice the main thread or a shared coroutine worker.
        val launch = FutureTask {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 3)
            builder.start()
        }
        thread(name = "debian-launch") { launch.run() }
        val process = launch.get()
        child = process
        if (stopped.get()) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
            frames.close()
            replies.close()
            return
        }
        val errors = ProcessErrors(process.errorStream, "debian-stderr")
        process.inputStream.use { readConsole(it, consume) }
        val code = process.waitFor()
        if (code != 0 && !stopped.get()) {
            val detail = errors.failureDetail(root.path to "[磁盘]", native.path to "[程序]")
            consume(Packet("FAIL", "软件虚拟机已退出（$code） $detail".toByteArray()))
        }
    }

    override fun disconnect() {
        stopped.set(true)
        files?.close()
        frames.close()
        replies.close()
        child?.let { process ->
            if (process.isAlive) process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
