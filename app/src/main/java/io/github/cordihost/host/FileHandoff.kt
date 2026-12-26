package io.github.cordihost.host

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.github.cordihost.MainActivity
import io.github.cordihost.agent.mediaType
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class FileActionKind { OPEN, SHARE }

/** Only called after a native UI selection or the separate agent consent step.
 * Never reuse an inbound Intent, URI or grant supplied by another application. */
internal suspend fun Context.offerFileCopy(
    workspace: WorkspaceFiles, folder: String, item: SharedFile, action: FileActionKind,
    progress: (Long) -> Unit, permitted: () -> Boolean
) = withContext(Dispatchers.IO) {
    require(!item.directory) { "请先将目录打包成文件" }
    SharedFile.join(folder, item.name)
    val cache = File(cacheDir, "agent-out")
    cache.mkdir()
    check(Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) { "分享缓存目录不可用" }
    val expiry = System.currentTimeMillis() - 24L * 3600 * 1000
    cache.listFiles()?.filter { it.lastModified() < expiry }?.forEach(::removeCopy)
    check(item.bytes <= cache.usableSpace) { "手机缓存空间不足" }
    val dir = File(cache, UUID.randomUUID().toString())
    check(dir.mkdir()) { "无法创建分享副本" }
    // Once startActivity has returned, the recipient may still need the file
    // even if cancellation reaches the IO dispatcher before the result does.
    var offered = false
    try {
        val copy = File(dir, item.name)
        Files.newOutputStream(copy.toPath(), CREATE_NEW).use { output ->
            workspace.get(item, output, folder, progress)
        }
        ensureActive()
        check(copy.length() == item.bytes) { "文件大小已改变，请刷新" }
        val uri = FileProvider.getUriForFile(this@offerFileCopy, packageName + ".handoff", copy)
        val intent = when (action) {
            FileActionKind.OPEN -> Intent(Intent.ACTION_VIEW).setDataAndType(uri, mediaType(item.name))
            FileActionKind.SHARE -> Intent(Intent.ACTION_SEND).setType(mediaType(item.name))
                .putExtra(Intent.EXTRA_STREAM, uri)
        }
        intent.clipData = ClipData.newRawUri(item.name, uri)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        showAppChooser(intent, { offered = true }, permitted)
    } finally {
        if (!offered) removeCopy(dir)
    }
}

private fun removeCopy(dir: File) {
    if (runCatching { UUID.fromString(dir.name).toString() }.getOrNull() != dir.name ||
        !Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) return
    dir.listFiles()?.forEach {
        if (Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)) it.delete()
    }
    dir.delete()
}

internal suspend fun Context.showAppChooser(
    intent: Intent, opened: () -> Unit = {}, permitted: () -> Boolean
) =
    withContext(Dispatchers.Main.immediate) {
        ensureActive()
        check(permitted()) { "请在当前会话中将 CordiHost 保持在前台" }
        val chooser = Intent.createChooser(intent, "选择应用").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.action == Intent.ACTION_SEND) {
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(this@showAppChooser, MainActivity::class.java)))
        }
        startActivity(chooser)
        opened()
    }
