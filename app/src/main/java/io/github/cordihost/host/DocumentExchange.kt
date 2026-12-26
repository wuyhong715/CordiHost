package io.github.cordihost.host

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.terminal.WorkspaceFiles
import io.github.cordihost.terminal.checkLength
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal fun textFileName(input: String): String {
    if (input.isBlank()) return "shared-" + System.currentTimeMillis() + ".txt"
    val name = input.trim().let { if (it.endsWith(".txt", ignoreCase = true)) it else "$it.txt" }
    SharedFile.checkName(name)
    return name
}

internal data class ExchangeState(
    val folder: String = "",
    val cursor: String = "",
    val items: List<SharedFile> = emptyList(),
    val working: String? = null,
    val bytes: Long = 0,
    val total: Long? = null,
    val message: String? = null,
    val failed: Boolean = false,
    val offering: Boolean = false,
    val show: Boolean = false
)

/** Picker and incoming-share imports belong only to the selected running
 * workspace. No Android path or URI is ever passed to an executable. */
internal class DocumentExchange(
    private val context: Context, private val scope: CoroutineScope,
    private val foreground: () -> Boolean,
    private val resolve: (Long) -> WorkspaceFiles?
) {
    private val resolver = context.contentResolver
    private val current = MutableStateFlow(ExchangeState())
    val state = current.asStateFlow()
    private var task: Job? = null

    fun reset() {
        task?.cancel()
        task = null
        current.value = ExchangeState()
    }

    fun cancel() = task?.cancel()
    fun shown() = current.update { it.copy(show = false) }

    fun refresh(run: Long, folder: String = state.value.folder, after: String = "") =
        launch(run, "读取中", folder, after) { _, _ -> null }

    fun importDocuments(run: Long, sources: List<Uri>) {
        if (sources.isNotEmpty()) importSelection(run, IncomingShare(sources, null), external = false)
    }

    fun importIncoming(run: Long, incoming: IncomingShare, textName: String = "") =
        importSelection(run, incoming, external = true, textName = textName)

    private fun importSelection(run: Long, selection: IncomingShare, external: Boolean, textName: String = ""): Boolean {
        val folder = if (external) "" else current.value.folder
        return launch(run, "正在导入", folder, show = external) { files, progress ->
            var path = ""
            val text = selection.text
            if (text != null) {
                path = SharedFile.join(folder, textFileName(textName))
                files.put(path, text.byteInputStream(), progress)
            }
            for ((index, source) in selection.documents.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (!external) checkDocument(source)
                val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
                val selected = resolver.query(source, columns, null, null, null)?.use { cursor ->
                    check(cursor.moveToFirst()) { "未找到文件" }
                    val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val bytes = if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size).takeIf { it >= 0 } else null
                    cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) to bytes
                }
                val name = checkNotNull(checkNotNull(selected) { "无法读取文件" }.first) { "无法读取文件名" }
                path = SharedFile.join(folder, name)
                val label = if (selection.documents.size == 1) "正在导入" else
                    "正在导入 " + (index + 1) + "/" + selection.documents.size
                val job = currentCoroutineContext()[Job]!!
                current.update { if (job.isActive) it.copy(working = label, total = selected.second, bytes = 0) else it }
                checkNotNull(resolver.openInputStream(source)) { "无法打开文件" }.use {
                    files.put(path, it.checkLength(selected.second), progress)
                }
            }
            if (selection.documents.size > 1) "已导入 " + selection.documents.size + " 个文件"
            else "已导入 ~/Share/$path"
        }
    }

    fun exportDocument(run: Long, file: SharedFile, folder: String, destination: Uri) =
        launch(run, "正在导出", folder, current.value.cursor, file.bytes) { files, progress ->
            checkDocument(destination)
            // Write straight to the user-selected provider. No multi-GiB cache copy.
            checkNotNull(resolver.openOutputStream(destination, "wt")) { "无法写入选中的文件" }.use {
                files.get(file, it, folder, progress)
            }
            "已导出 " + file.name
        }

    /** This is a button in the Android file picker. Shell and MCP requests
     * have their own bridge and must still pass its session and prompt checks. */
    fun offerCopy(run: Long, file: SharedFile, folder: String, kind: FileActionKind): Boolean {
        val listing = current.value
        if (!foreground() || file.directory || folder != listing.folder || file !in listing.items) return false
        return launch(run, "正在准备副本", folder, listing.cursor, file.bytes, offering = true) { files, progress ->
            context.offerFileCopy(files, folder, file, kind, progress) {
                foreground() && resolve(run) === files
            }
            "已打开应用选择器"
        }
    }

    private fun checkDocument(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT &&
            DocumentsContract.isDocumentUri(context, uri)) { "请使用系统文件选择器" }
    }

    private fun launch(
        run: Long, title: String, folder: String, cursor: String = "", total: Long? = null,
        show: Boolean = false, offering: Boolean = false, action: suspend (WorkspaceFiles, (Long) -> Unit) -> String?
    ): Boolean {
        val files = resolve(run) ?: return false
        if (task?.isCompleted == false) return false
        current.update { it.copy(working = title, bytes = 0, total = total, message = null, failed = false,
            offering = offering, show = show) }
        // Store the owner before a small local copy can complete. Its result
        // and cancellation are applied only to this particular operation.
        val operation = scope.launch(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext()[Job]!!
            try {
                val next = withContext(Dispatchers.IO) {
                    var last = 0L
                    val message = action(files) { bytes ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 100) {
                            last = now
                            current.update { if (job.isActive) it.copy(bytes = bytes) else it }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    ExchangeState(folder, cursor, files.list(folder, cursor), message = message)
                }
                if (resolve(run) === files && task === job) current.update { next.copy(show = it.show) }
            } catch (failure: Exception) {
                val reason = when (failure) {
                    is CancellationException -> "已取消"
                    is IllegalArgumentException, is IllegalStateException -> failure.message ?: "文件操作失败"
                    is SecurityException -> "文件访问权限不足，请重新选择"
                    is ErrnoException -> when (failure.errno) {
                        OsConstants.ENOSPC -> "存储空间不足"
                        OsConstants.EACCES, OsConstants.EPERM -> "系统不允许访问这个文件"
                        OsConstants.ENOENT -> "文件已移动或删除，请刷新"
                        else -> "文件操作失败"
                    }
                    is IOException -> "无法读写文件，请检查连接和可用空间"
                    else -> "文件操作失败，请刷新后重试"
                }
                if (task === job && resolve(run) === files) {
                    val detail = if (title == "正在导出") "。目标可能包含不完整的文件" else ""
                    current.update { it.copy(working = null, offering = false,
                        message = reason + detail, failed = failure !is CancellationException) }
                }
                if (failure is CancellationException) throw failure
            }
        }
        task = operation
        operation.start()
        return true
    }
}
