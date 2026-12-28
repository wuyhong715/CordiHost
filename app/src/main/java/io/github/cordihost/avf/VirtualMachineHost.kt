package io.github.cordihost.avf

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import androidx.annotation.Keep
import io.github.cordihost.host.ProcessErrors
import io.github.cordihost.host.RuntimePolicy
import java.io.File
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Constructed only by Shizuku v13+ with the client's package context. */
@Keep
class VirtualMachineHost @Keep constructor(private val context: Context) : IVirtualMachineHost.Stub() {
    private val owner = context.applicationInfo.uid
    private var active: CancellableRun? = null
    private val display = AvfDisplayBridge()
    private val fixedLimit by lazy {
        // The virt APEX can be updated independently of the Android SDK.
        // Only parse help, with no config or disk. Check that the installed
        // parser actually validates the value before reporting success.
        val processors = Runtime.getRuntime().availableProcessors()
        val valid = if (processors > 1) helpExit("--cpu-topology=cpu_count=2") else null
        val invalid = if (valid == 0) helpExit("--cpu-topology=cpu_count=invalid") else null
        RuntimePolicy.fixedCpuLimit(processors, valid, invalid)
    }

    private fun helpExit(option: String): Int? = runCatching {
        val child = ProcessBuilder(VM, "run", option, "--help")
            .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        try {
            if (child.waitFor(2, TimeUnit.SECONDS)) child.exitValue() else null
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }.getOrNull()

    override fun fixedCpuLimit(): Int {
        enforceCaller()
        return fixedLimit
    }

    override fun setDisplaySurface(surface: Surface) {
        enforceCaller()
        display.attach(surface)
    }

    override fun clearDisplaySurface() {
        enforceCaller()
        display.detach()
    }

    @Synchronized
    override fun startGfxstream(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                                internet: Boolean, width: Int, height: Int, dpi: Int,
                                refreshRate: Int, console: ParcelFileDescriptor) {
        try {
            enforceCaller()
            check(AvfGfxstream.frameworkAvailable()) { "此 Android 版本没有 AVF gfxstream API" }
            require(memoryMiB in RuntimePolicy.memoryChoices)
            require(diskGiB in RuntimePolicy.diskChoices)
            check(active == null) { "已有虚拟机正在运行" }
            val topology = RuntimePolicy.topology(cpuCount, if (cpuCount > 1) fixedLimit else 1)
            val run = GfxstreamGuestRun(
                context, GuestStore(context, instance), memoryMiB, diskGiB, cpuCount, topology, internet, console,
                AvfDisplaySpec(width, height, dpi, refreshRate)
            )
            active = run
            thread(name = "avf-gfxstream-owner") {
                try {
                    run.boot()
                } finally {
                    synchronized(this@VirtualMachineHost) { active = null }
                    display.detach()
                    run.close()
                }
            }
        } catch (e: Exception) {
            console.close()
            throw e
        }
    }

    private fun enforceCaller() {
        if (owner < 10000 || Binder.getCallingUid() != owner) throw SecurityException("无权访问虚拟机")
        check(Process.myUid() == 2000 || Process.myUid() == 0)
    }

    override fun probe(): String {
        enforceCaller()
        if (!File(VM).canExecute()) return "MISSING"
        if (Process.myUid() == 2000) {
            val missing = listOf("MANAGE_VIRTUAL_MACHINE", "USE_CUSTOM_VIRTUAL_MACHINE").filter {
                context.packageManager.checkPermission("android.permission.$it", "com.android.shell") !=
                    PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) return "DENIED\n${missing.joinToString()}"
        }
        // Some devices include the AVF binaries even when the kernel has no KVM.
        // Avoid starting virtmgr there. A permission error is inconclusive.
        try {
            Os.stat("/dev/kvm")
        } catch (e: android.system.ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return "NO_KVM"
        }
        val child = ProcessBuilder(VM, "info").redirectErrorStream(true).start()
        try {
            val result = StringBuilder()
            val reader = thread(isDaemon = true) {
                runCatching {
                    child.inputStream.bufferedReader().use { input ->
                        val block = CharArray(2048)
                        while (true) {
                            val n = input.read(block)
                            if (n < 0) break
                            if (result.length < 16384) result.append(block, 0, n)
                        }
                    }
                }
            }
            if (!child.waitFor(8, TimeUnit.SECONDS)) return "TIMEOUT"
            reader.join(1000)
            check(!reader.isAlive) { "读取 AVF 信息超时" }
            return "${child.exitValue()}\n$result"
        } finally {
            if (child.isAlive) child.destroyForcibly()
        }
    }

    @Synchronized
    override fun start(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                       internet: Boolean, console: ParcelFileDescriptor) {
        startInternal(instance, memoryMiB, diskGiB, cpuCount, internet, false, console)
    }

    @Synchronized
    override fun startProtected(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                                internet: Boolean, console: ParcelFileDescriptor) {
        startInternal(instance, memoryMiB, diskGiB, cpuCount, internet, true, console)
    }

    private fun startInternal(instance: String, memoryMiB: Int, diskGiB: Int, cpuCount: Int,
                              internet: Boolean, protectedVm: Boolean, console: ParcelFileDescriptor) {
        try {
            enforceCaller()
            require(memoryMiB in RuntimePolicy.memoryChoices)
            require(diskGiB in RuntimePolicy.diskChoices)
            check(active == null) { "已有虚拟机正在运行" }
            val topology = RuntimePolicy.topology(cpuCount, if (cpuCount > 1) fixedLimit else 1)
            val run = GuestRun(
                GuestStore(context, instance), memoryMiB, diskGiB, topology, internet, protectedVm, console
            )
            active = run
            thread(name = "avf-owner") {
                try {
                    run.boot()
                } finally {
                    synchronized(this@VirtualMachineHost) { active = null }
                    display.detach()
                    run.close()
                }
            }
        } catch (e: Exception) {
            console.close()
            throw e
        }
    }

    @Synchronized
    override fun stop() {
        enforceCaller()
        active?.cancel()
    }

    @Synchronized
    override fun diskCapacity(instance: String): Int {
        enforceCaller()
        return GuestStore(context, instance).diskCapacity()
    }

    @Synchronized
    override fun deleteDisk(instance: String) {
        enforceCaller()
        check(active == null) { "请先关闭虚拟机" }
        GuestStore(context, instance).delete()
    }

    @Synchronized
    override fun destroy() {
        // Reserved Shizuku lifecycle transaction. Its sender is the broker.
        val caller = Binder.getCallingUid()
        if (caller != Process.myUid() && caller != owner) throw SecurityException()
        active?.cancel()
        exitProcess(0)
    }

    private interface CancellableRun {
        fun cancel()
        fun close()
    }

    private class GuestRun(
        val store: GuestStore,
        val memoryMiB: Int,
        val diskGiB: Int,
        val topology: String,
        val internet: Boolean,
        val protectedVm: Boolean,
        val console: ParcelFileDescriptor
    ) : CancellableRun {
        private val cancelled = AtomicBoolean(false)
        @Volatile private var child: java.lang.Process? = null

        override fun cancel() {
            cancelled.set(true)
            child?.destroyForcibly()
        }

        override fun close() {
            cancel()
            runCatching { Os.shutdown(console.fileDescriptor, OsConstants.SHUT_RDWR) }
            console.close()
        }

        fun boot() {
            val writer = ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.dup(console.fileDescriptor)
            )
            fun status(kind: String, text: String) {
                check(!cancelled.get()) { "已取消" }
                val body = Base64.getEncoder().encodeToString(text.toByteArray())
                writer.write("CH1 $kind $body\n".toByteArray())
            }
            writer.use {
                var vmLog: File? = null
                try {
                    status("LOG", "stage=start mode=${if (protectedVm) "protected" else "non-protected"} memoryMiB=$memoryMiB diskGiB=$diskGiB cpuTopology=$topology internet=$internet")
                    val config = store.prepare(memoryMiB, diskGiB, internet, protectedVm) { status("PREP", it) }
                    status("LOG", "stage=config-ready protected=$protectedVm path=${config.path}")
                    status("BOOT", if (protectedVm) "CordiHost protected" else "CordiHost")
                    val vmLogFile = File(checkNotNull(config.parent), "vm.log")
                    if (vmLogFile.exists()) check(vmLogFile.delete()) { "无法清理旧的 VMM 日志" }
                    vmLog = vmLogFile
                    // AOSP vm run otherwise duplicates stdout for both the
                    // serial console and VM log. Keep hvc0 byte-transparent
                    // while retaining the VMM log for post-mortem reporting.
                    val process = ProcessBuilder(
                        VM, "run", "--name", "CordiHost", "--cpu-topology", topology,
                        "--log", vmLogFile.path, config.path
                    ).start()
                    child = process
                    status("LOG", "stage=process-started")
                    if (cancelled.get()) {
                        process.destroyForcibly()
                        return
                    }
                    val errors = ProcessErrors(process.errorStream, "avf-stderr")
                    thread(name = "avf-console-in", isDaemon = true) {
                        runCatching {
                            val peer = ParcelFileDescriptor.dup(console.fileDescriptor)
                            ParcelFileDescriptor.AutoCloseInputStream(peer).use { input ->
                                val bytes = ByteArray(16384)
                                while (true) {
                                    val n = input.read(bytes)
                                    if (n < 0) break
                                    process.outputStream.write(bytes, 0, n)
                                    process.outputStream.flush()
                                }
                            }
                        }
                        if (process.isAlive) process.destroyForcibly()
                    }
                    // vm run holds the AVF binder for the lifetime of the VM.
                    process.inputStream.use { input -> input.copyTo(writer, 32768) }
                    val code = process.waitFor()
                    status("LOG", "stage=process-exit code=$code cancelled=${cancelled.get()}")
                    readTail(vmLogFile)?.let { status("LOG", "stage=vm-log text=$it") }
                    if (code != 0 && !cancelled.get()) {
                        val detail = errors.failureDetail(checkNotNull(config.parent) to "[磁盘]")
                        status("LOG", "stage=process-failure stderr=${detail.ifBlank { "<empty>" }}")
                        status("FAIL", "AVF 已退出（$code） $detail")
                    }
                } catch (e: Exception) {
                    vmLog?.let { readTail(it)?.let { text -> runCatching { status("LOG", "stage=vm-log text=$text") } } }
                    status("LOG", "stage=exception type=${e.javaClass.name} message=${e.message ?: ""}")
                    runCatching { status("FAIL", (e.message ?: "AVF 启动失败").take(512)) }
                }
            }
        }

        private fun readTail(file: File): String? = runCatching {
            if (!file.isFile) null else file.readText().takeLast(12000).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private class GfxstreamGuestRun(
        val context: Context,
        val store: GuestStore,
        val memoryMiB: Int,
        val diskGiB: Int,
        val cpuCount: Int,
        val topology: String,
        val internet: Boolean,
        val console: ParcelFileDescriptor,
        val display: AvfDisplaySpec
    ) : CancellableRun {
        private val cancelled = AtomicBoolean(false)
        @Volatile private var vm: AvfGfxstreamRunner.Console? = null
        @Volatile private var fallbackProcess: java.lang.Process? = null

        override fun cancel() {
            cancelled.set(true)
            vm?.close?.invoke()
            fallbackProcess?.destroyForcibly()
        }

        override fun close() {
            cancel()
            runCatching { Os.shutdown(console.fileDescriptor, OsConstants.SHUT_RDWR) }
            console.close()
        }

        fun boot() {
            val writer = ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.dup(console.fileDescriptor)
            )
            writer.use {
                var prepared: File? = null
                try {
                    val config = store.prepare(memoryMiB, diskGiB, internet) { text ->
                        val body = Base64.getEncoder().encodeToString(text.toByteArray())
                        writer.write("CH1 PREP $body\n".toByteArray())
                    }
                    prepared = config
                    val root = checkNotNull(config.parentFile)
                    val image = context.assets.open("guest/manifest.json").bufferedReader().use {
                        GuestImage.parse(it.readText())
                    }
                    writer.write("CH1 BOOT ${Base64.getEncoder().encodeToString("CordiHost gfxstream".toByteArray())}\n".toByteArray())
                    val runner = AvfGfxstreamRunner(
                        context = context,
                        root = root,
                        params = image.params,
                        memoryMiB = memoryMiB,
                        cpuCount = cpuCount,
                        topology = topology,
                        internet = internet,
                        display = display
                    )
                    val console = runner.start()
                    vm = console
                    thread(name = "avf-gfxstream-console-in", isDaemon = true) {
                        runCatching {
                            val peer = ParcelFileDescriptor.dup(this@GfxstreamGuestRun.console.fileDescriptor)
                            ParcelFileDescriptor.AutoCloseInputStream(peer).use { input ->
                                input.copyTo(console.input)
                            }
                        }
                        runCatching { console.input.close() }
                    }
                    console.output.copyTo(writer, 32768)
                } catch (e: Exception) {
                    if (!cancelled.get()) {
                        if (prepared != null && runCompatible(prepared, writer)) return
                        val body = Base64.getEncoder().encodeToString(
                            (e.message ?: "AVF gfxstream 启动失败").take(512).toByteArray()
                        )
                        writer.write("CH1 FAIL $body\n".toByteArray())
                    }
                }
            }
        }

        private fun runCompatible(config: File, writer: OutputStream): Boolean {
            val process = runCatching {
                ProcessBuilder(VM, "run", "--name", "CordiHost", "--cpu-topology", topology,
                    "--log", "/dev/null", config.path).start()
            }.getOrNull() ?: return false
            fallbackProcess = process
            try {
                thread(name = "avf-gfxstream-fallback-console-in", isDaemon = true) {
                    runCatching {
                        val peer = ParcelFileDescriptor.dup(console.fileDescriptor)
                        ParcelFileDescriptor.AutoCloseInputStream(peer).use { input ->
                            input.copyTo(process.outputStream)
                        }
                    }
                    if (process.isAlive) process.destroyForcibly()
                }
                process.inputStream.use { it.copyTo(writer, 32768) }
                return process.waitFor() == 0 && !cancelled.get()
            } catch (_: Exception) {
                return false
            } finally {
                fallbackProcess = null
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    private companion object {
        const val VM = "/apex/com.android.virt/bin/vm"
    }
}
