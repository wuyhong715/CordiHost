package io.github.cordihost.avf

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import io.github.cordihost.host.RuntimePolicy
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream

/**
 * Two separate stores. The AVF service owns the shell-accessible directory.
 * AVF instances run under the virtualization service and own a private disk.
 */
internal class GuestStore(
    private val context: Context,
    instance: String,
    parent: File = File("/data/local/tmp")
) {
    private val assets = GuestAssetStore(context)
    private val root = File(parent, GuestImage.folder(context.applicationInfo.uid, instance))
    private val generated = GuestImage.names + listOf("vm.json", "install.part", "boot.version", "vm.log")

    private fun validateDirectory() {
        val st = Os.lstat(root.path)
        check(OsConstants.S_ISDIR(st.st_mode) && st.st_uid == Process.myUid() && st.st_mode and 63 == 0) {
            "磁盘目录权限异常"
        }
    }

    private fun existing(name: String): File? {
        val file = File(root, name)
        val stat = try {
            Os.lstat(file.path)
        } catch (e: android.system.ErrnoException) {
            if (e.errno == OsConstants.ENOENT) return null
            throw e
        }
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L) {
            "虚拟机文件类型或归属异常"
        }
        return file
    }

    fun diskCapacity(): Int {
        if (!root.exists()) return 0
        validateDirectory()
        val size = existing("root.img")?.length() ?: return 0
        return RuntimePolicy.diskChoices.firstOrNull { RuntimePolicy.diskBytes(it) == size }
            ?: error("已有磁盘长度异常，已保留原文件")
    }

    private fun replace(name: String, writer: (RandomAccessFile) -> Unit) {
        val part = File(root, "install.part")
        existing(part.name)?.let { java.nio.file.Files.delete(it.toPath()) }
        check(part.createNewFile())
        try {
            Os.chmod(part.path, 384) // 0600
            RandomAccessFile(part, "rw").use { writer(it) }
            Os.rename(part.path, File(root, name).path)
        } finally {
            if (part.exists()) part.delete()
        }
    }

    fun prepare(memoryMiB: Int, diskGiB: Int = 4, internet: Boolean = false,
                protectedVm: Boolean = false, progress: (String) -> Unit): File {
        val requested = RuntimePolicy.diskBytes(diskGiB)
        if (!root.exists()) Os.mkdir(root.path, 448) // 0700
        validateDirectory()
        val manifest = assets.open("manifest.json").bufferedReader().use { it.readText() }
        val image = GuestImage.parse(manifest)
        val disk = existing("root.img")
        val current = diskCapacity()
        val total = image.files.sumOf { it.packedSize }
        if (disk == null) {
            val packed = image.files.last().packedSha256 != null
            val required = if (packed) maxOf(2 * RuntimePolicy.GIB, total + 256L * 1024 * 1024)
                else 2 * RuntimePolicy.GIB
            check(root.usableSpace >= required) { "首次部署空间不足，建议预留 3 GiB 以上" }
        }
        // Keep the matching kernel and modules for an existing persistent root.
        val version = existing("boot.version")?.readText()
        if (disk != null) {
            check(!version.isNullOrBlank() && existing("kernel") != null && existing("initrd") != null) {
                "已有系统缺少引导文件，磁盘已保留"
            }
        } else {
            var finished = 0L
            var last = -1L
            for (entry in image.files) {
                if (entry.name == "root.img") {
                    replace("boot.version") { it.write(image.kernelVersion.toByteArray()) }
                }
                replace(entry.name) { output ->
                    assets.open("${entry.name}.chz").use { source ->
                        val reader = entry.gzipMembers?.let { MemberInputStream(source, entry.packedSize, it) }
                            ?: GZIPInputStream(source, 128 * 1024)
                        reader.use { input ->
                            unpackSparse(input, output, entry) { bytes ->
                                val percent = ((finished + bytes) * 100 / total).coerceAtMost(99)
                                if (percent != last) {
                                    last = percent
                                    progress("${entry.name} $percent")
                                }
                            }
                        }
                    }
                }
                finished += entry.packedSize
            }
            progress("root.img 100")
        }
        // Never shrink a disk. Growth is sparse and the guest expands the
        // mounted ext4 filesystem on boot, including after an interrupted boot.
        if (diskGiB > maxOf(current, 4)) {
            val file = checkNotNull(existing("root.img"))
            RandomAccessFile(file, "rw").use {
                check(it.length() == RuntimePolicy.diskBytes(maxOf(current, 4)))
                it.setLength(requested)
                it.fd.sync()
            }
        }
        replace("vm.json") {
            it.write(image.config(root.path, memoryMiB, internet, protectedVm).toByteArray())
        }
        return File(root, "vm.json")
    }

    fun delete() {
        if (!root.exists()) return
        validateDirectory()
        for (name in generated) existing(name)?.let { java.nio.file.Files.delete(it.toPath()) }
        java.nio.file.Files.delete(root.toPath())
    }
}
