package io.github.cordihost.avf

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Debian images are too large to ship inside the installable APK.  The
 * release APK keeps the small manifest and downloads the tested image bundle
 * into app-private storage on first AVF or PRoot start.
 *
 * The archive is verified against the SHA-256 sidecar published beside the
 * GitHub Release asset before it is extracted.  Extraction is done into a
 * temporary directory and committed only after every required file has been
 * written and the manifest has been parsed successfully.
 */
internal class GuestAssetStore(private val context: Context) {
    enum class Need { AVF, PROOT }

    private val store = File(context.noBackupFilesDir, "guest")
    private val version: String
        get() = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.7.2"

    private val releaseBase: String
        get() = "https://github.com/wuyhong715/CordiHost/releases/download/v$version"

    fun hasManifest(): Boolean = runCatching {
        if (File(store, "manifest.json").isFile) true
        else context.assets.list("guest")?.contains("manifest.json") == true
    }.getOrDefault(false)

    /** Open an installed file, falling back to the small manifest bundled APK. */
    fun open(name: String): InputStream {
        val external = File(store, name)
        if (external.isFile) return FileInputStream(external)
        return context.assets.open("guest/$name")
    }

    /** Ensure only the files needed by the selected backend are present. */
    @Synchronized
    fun ensure(need: Need, progress: (String) -> Unit = {}): File {
        val files = when (need) {
            Need.AVF -> avfFiles
            Need.PROOT -> prootFiles
        }
        if (bundledComplete(files)) return store
        if (complete(files)) return store
        val work = File(context.noBackupFilesDir, "guest-${need.name.lowercase()}.part")
        work.deleteRecursively()
        check(work.mkdirs()) { "无法创建 Debian 资源目录" }
        val archive = File(context.noBackupFilesDir, "guest-${need.name.lowercase()}.zip.part")
        archive.delete()
        try {
            installManifest()
            progress("正在下载 Debian ${if (need == Need.AVF) "AVF" else "PRoot"} 运行时")
            val archiveFile = archiveName(need)
            download(archive, archiveFile, progress)
            progress("正在校验 Debian 运行时")
            val expected = downloadText("$archiveFile.sha256")
                .trim().lineSequence().firstOrNull()?.trim()?.split(Regex("\\s+"))?.firstOrNull()
            check(expected?.matches(Regex("[a-fA-F0-9]{64}")) == true) {
                "缺少 Debian 运行时校验值"
            }
            val actual = sha256(archive)
            check(actual.equals(expected, ignoreCase = true)) { "Debian 运行时校验失败" }
            progress("正在准备 Debian 运行时")
            extract(archive, work)
            for (name in files) check(File(work, name).isFile) { "Debian 运行时缺少 $name" }
            check(store.mkdirs() || store.isDirectory)
            check(hasManifest()) { "APK 缺少 Debian manifest" }
            open("manifest.json").bufferedReader().use { GuestImage.parse(it.readText()) }
            for (name in files) {
                val source = File(work, name)
                val destination = File(store, name)
                val part = File(store, "$name.part")
                part.delete()
                check(source.renameTo(part)) { "无法写入 Debian 运行时" }
                check(part.renameTo(destination)) { "无法提交 Debian 运行时" }
            }
            File(store, ".cordi-guest-version").writeText(version + "\n")
            progress("Debian 运行时已就绪")
            return store
        } catch (failure: Throwable) {
            work.deleteRecursively()
            throw failure
        } finally {
            archive.delete()
            work.deleteRecursively()
        }
    }

    private fun complete(files: List<String>): Boolean {
        if (!hasManifest()) return false
        val marker = File(store, ".cordi-guest-version")
        if (!marker.isFile || runCatching { marker.readText().trim() != version }.getOrDefault(true)) return false
        return files.all { File(store, it).isFile && File(store, it).length() > 0L }
    }

    private fun bundledComplete(files: List<String>): Boolean = runCatching {
        val names = context.assets.list("guest")?.toSet() ?: emptySet()
        "manifest.json" in names && files.all { it in names }
    }.getOrDefault(false)

    private fun installManifest() {
        if (File(store, "manifest.json").isFile) return
        check(store.mkdirs() || store.isDirectory) { "无法创建 Debian 资源目录" }
        val part = File(store, "manifest.json.part")
        part.delete()
        context.assets.open("guest/manifest.json").use { input ->
            FileOutputStream(part).use { output -> input.copyTo(output) }
        }
        check(part.renameTo(File(store, "manifest.json"))) { "无法保存 Debian manifest" }
    }

    private fun download(output: File, name: String, progress: (String) -> Unit) {
        val connection = openConnection("$releaseBase/$name")
        try {
            val total = connection.contentLengthLong
            var copied = 0L
            connection.inputStream.use { input ->
                FileOutputStream(output).use { out ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        copied += count
                        if (total > 0L) {
                            progress("正在下载 Debian 运行时 · ${(copied * 100 / total).toInt()}%")
                        } else if (copied % (16L * 1024 * 1024) < count) {
                            progress("正在下载 Debian 运行时 · ${copied / 1024 / 1024} MiB")
                        }
                    }
                    out.fd.sync()
                }
            }
            check(copied > 0L) { "Debian 运行时下载为空" }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadText(name: String): String {
        val connection = openConnection("$releaseBase/$name")
        return try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 120_000
        connection.setRequestProperty("User-Agent", "CordiHost/$version")
        connection.connect()
        check(connection.responseCode in 200..299) { "下载 Debian 运行时失败（HTTP ${connection.responseCode}）" }
        return connection
    }

    private fun extract(archive: File, target: File) {
        ZipInputStream(FileInputStream(archive).buffered(1024 * 1024)).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val entry = input.nextEntry ?: break
                val name = entry.name
                check(name.isNotEmpty() && !name.startsWith('/') &&
                    !name.contains("\u0000") && name.split('/').none { it == ".." }) {
                    "Debian 运行时路径非法"
                }
                val destination = File(target, name)
                check(destination.canonicalPath.startsWith(target.canonicalPath + File.separator)) {
                    "Debian 运行时路径越界"
                }
                if (entry.isDirectory) {
                    check(destination.mkdirs() || destination.isDirectory)
                } else {
                    destination.parentFile?.let { check(it.mkdirs() || it.isDirectory) }
                    FileOutputStream(destination).use { output ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                        output.fd.sync()
                    }
                    destination.setLastModified(0L)
                }
                input.closeEntry()
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun archiveName(need: Need) = when (need) {
        Need.AVF -> "CordiHost-$version-guest-avf.zip"
        Need.PROOT -> "CordiHost-$version-guest-proot.zip"
    }

    private val avfFiles = listOf("kernel.chz", "initrd.chz", "root.img.chz")
    private val prootFiles = listOf("proot-rootfs.chz")
}
