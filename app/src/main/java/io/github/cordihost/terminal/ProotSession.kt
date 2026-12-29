package io.github.cordihost.terminal

import android.content.Context
import android.net.ConnectivityManager
import io.github.cordihost.avf.GuestAssetStore
import io.github.cordihost.host.HostState
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** A Debian userspace launched with PRoot as the application UID.
 *
 * The bridge uses stdin/stdout directly. This keeps file, desktop and Agent
 * traffic on the same framed stream and avoids an extra socket relay. PRoot's
 * root identity is confined to the userspace tree and never grants Android
 * host privileges.
 */
internal class ProotSession(
    private val context: Context,
    private val state: HostState,
    private val progress: (String) -> Unit = {}
) : LinuxSession() {
    private val stopped = AtomicBoolean()
    @Volatile private var child: Process? = null
    private var rootfs: File? = null

    override val output: OutputStream
        get() = child?.outputStream ?: throw IOException("PRoot 尚未启动")

    override fun receive(consume: (Packet) -> Unit) {
        val root = ProotRootfs(context, progress).ensure()
        rootfs = root
        prepareDns(root)
        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libcordiproot.so")
        check(proot.canExecute()) { "此安装包缺少对应架构的 PRoot" }
        val command = listOf(
            proot.path, "-0", "-r", root.path,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-w", "/home/cordi",
            "/usr/local/sbin/cordi-bridge", "--stdio"
        )
        // stderr must not be merged into the framed bridge stdout stream.
        val builder = ProcessBuilder(command).directory(root).redirectErrorStream(false)
        builder.environment().apply {
            clear()
            put("LD_LIBRARY_PATH", native.path)
            put("HOME", "/home/cordi")
            put("USER", "cordi")
            put("LOGNAME", "cordi")
            put("PATH", "/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin")
            put("TERM", "xterm-256color")
            put("LANG", "C.UTF-8")
            put("DISPLAY", ":0")
            put("XDG_RUNTIME_DIR", "/run/user/1000")
            put("NO_PROXY", "127.0.0.1,localhost,::1")
            put("no_proxy", "127.0.0.1,localhost,::1")
        }
        consume(Packet("BOOT", byteArrayOf()))
        val process = builder.start()
        child = process
        Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) progress("PRoot stderr: ${line.take(400)}")
                }
            }
        }.apply { name = "cordi-proot-stderr"; isDaemon = true }.start()
        if (stopped.get()) {
            process.destroyForcibly()
            return
        }
        process.inputStream.use { readConsole(it, consume) }
        val code = process.waitFor()
        if (code != 0 && !stopped.get()) {
            consume(Packet("FAIL", "PRoot 已退出（$code）".toByteArray()))
        }
    }

    override fun disconnect() {
        stopped.set(true)
        files?.close()
        child?.let { process ->
            runCatching { process.outputStream.close() }
            if (process.isAlive) {
                process.destroy()
                if (!process.waitFor(1200, TimeUnit.MILLISECONDS)) process.destroyForcibly()
            }
        }
        child = null
    }

    private fun prepareDns(root: File) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val servers = (manager.activeNetwork?.let { manager.getLinkProperties(it)?.dnsServers ?: emptyList() }
            ?: emptyList())
            .mapNotNull { it.hostAddress?.takeIf(String::isNotBlank) }
        val content = (servers.ifEmpty { listOf("1.1.1.1", "8.8.8.8") })
            .joinToString("\n", postfix = "\n") { "nameserver $it" }
        runCatching {
            File(root, "etc/resolv.conf").apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }.onFailure { progress("PRoot DNS 配置失败") }
    }
}

/** Extracts the immutable APK rootfs once into private writable storage. */
internal class ProotRootfs(
    private val context: Context,
    private val progress: (String) -> Unit = {}
) {
    private val assets = GuestAssetStore(context)
    private val store = File(context.noBackupFilesDir, "proot-rootfs")
    private val marker = File(store, ".cordi-rootfs-v1")

    @Synchronized fun ensure(): File {
        val version = runCatching {
            assets.open("manifest.json").bufferedReader().use { reader ->
                JSONObject(reader.readText()).getJSONObject("files")
                    .getJSONObject("proot-rootfs.tar").getString("sha256")
            }
        }.getOrNull() ?: "v1"
        val installed = runCatching { if (marker.isFile) marker.readText().trim() else null }.getOrNull()
        if (installed == version &&
            File(store, "usr/bin/python3").canExecute()) return store
        val temporary = File(context.noBackupFilesDir, "proot-rootfs.part")
        temporary.deleteRecursively()
        check(temporary.mkdirs()) { "无法创建 PRoot rootfs 目录" }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val tar = File(native, "libbusybox.so")
        check(tar.canExecute()) { "此安装包缺少 BusyBox tar" }
        progress("正在解压 Debian PRoot rootfs")
        val process = ProcessBuilder(tar.path, "tar", "-xzf", "-", "-C", temporary.path)
            .redirectErrorStream(true).start()
        try {
            assets.open("proot-rootfs.chz").use { input ->
                process.outputStream.use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        total += count
                        if (total % (8L * 1024 * 1024) < count) progress("PRoot rootfs 已读取 ${total / 1024 / 1024} MiB")
                    }
                }
            }
            val output = process.inputStream.bufferedReader().use { it.readText().take(2000) }
            check(process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "PRoot rootfs 解压失败" + if (output.isBlank()) "" else "：$output"
            }
            check(File(temporary, "usr/bin/python3").canExecute()) { "PRoot rootfs 内容不完整" }
            File(temporary, ".cordi-rootfs-v1").writeText(version + "\n")
            store.deleteRecursively()
            check(temporary.renameTo(store)) { "无法提交 PRoot rootfs" }
            progress("PRoot rootfs 已就绪")
            return store
        } catch (failure: Throwable) {
            process.destroyForcibly()
            temporary.deleteRecursively()
            throw failure
        }
    }
}
