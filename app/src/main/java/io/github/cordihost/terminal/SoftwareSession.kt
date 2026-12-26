package io.github.cordihost.terminal

import android.content.Context
import io.github.cordihost.avf.GuestImage
import io.github.cordihost.avf.GuestStore
import io.github.cordihost.host.HostState
import io.github.cordihost.host.NetworkMode
import io.github.cordihost.host.RuntimePolicy
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Fixed hardware and transport. Only the console relay provides networking.
 * The VM has no host filesystem share, network listener, monitor or KVM access. */
internal fun softwareCommand(
    native: File, root: File, firmware: File, params: String, state: HostState
): List<String> {
    require(state.software && state.memory in RuntimePolicy.memoryChoices)
    require(state.processorCount in 1..4 && ',' !in root.path && "console=hvc0" in params)
    return listOf(
        File(native, "libcordiqemu.so").path, "-no-user-config", "-L", firmware.path,
        "-machine", "virt", "-cpu", "max", "-accel", "tcg,thread=multi,tb-size=64",
        "-smp", state.processorCount.toString(), "-m", state.memory.toString(),
        "-nodefaults", "-display", "none", "-monitor", "none", "-nic", "none",
        "-serial", "none", "-no-reboot",
        "-kernel", File(root, "kernel").path, "-initrd", File(root, "initrd").path,
        "-append", if (state.networkMode == NetworkMode.INTERNET) "$params cordihost.public=1" else params,
        "-drive", "file=" + File(root, "root.img").path + ",if=none,format=raw,id=root",
        "-device", "virtio-blk-pci,drive=root", "-device", "virtio-serial-pci",
        "-chardev", "stdio,id=console,signal=off", "-device", "virtconsole,chardev=console"
    )
}

/** Optional and explicit. Runs as a normal child of the app, without Shizuku. */
internal class SoftwareSession(
    private val context: Context, private val instance: String, private val state: HostState
) : LinuxSession() {
    private val stopped = AtomicBoolean()
    @Volatile private var child: Process? = null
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
        val temp = File(context.cacheDir, "qemu").apply { mkdirs() }
        val firmware = File(temp, "firmware").apply { mkdirs() }
        val image = context.assets.open("guest/manifest.json").bufferedReader().use { GuestImage.parse(it.readText()) }
        val builder = ProcessBuilder(softwareCommand(native, root, firmware, image.params, state)).directory(root)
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
            return
        }
        // Keep emulator diagnostics separate from the framed byte stream.
        val errors = StringBuffer()
        val drain = thread(name = "debian-stderr", isDaemon = true) {
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    val buf = CharArray(1024)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        synchronized(errors) {
                            errors.append(buf, 0, n)
                            if (errors.length > 2048) errors.delete(0, errors.length - 2048)
                        }
                    }
                }
            }
        }
        process.inputStream.use { readConsole(it, consume) }
        val code = process.waitFor()
        drain.join(800)
        if (code != 0 && !stopped.get()) {
            val detail = errors.toString().replace(root.path, "[磁盘]").replace(native.path, "[程序]").trim().takeLast(320)
            consume(Packet("FAIL", "软件虚拟机已退出（$code） $detail".toByteArray()))
        }
    }

    override fun disconnect() {
        stopped.set(true)
        files?.close()
        child?.let { process ->
            if (process.isAlive) process.destroy()
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }
}
