package io.github.cordihost.host

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ExchangeState(
    val items: List<SharedFile> = emptyList(),
    val working: String? = null,
    val bytes: Long = 0,
    val message: String? = null,
    val failed: Boolean = false
)

/** Only start copies from an explicit picker result, bound to the same running session.
 * There are no persistent grants, directory grants, paths from intents or shell commands.
 */
internal class DocumentExchange(
    private val context: Context,
    private val scope: CoroutineScope,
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

    fun refresh(run: Long) = launch(run, "读取中") { _, _ -> null }

    fun importDocument(run: Long, source: Uri) = launch(run, "正在导入") { files, progress ->
        checkDocument(source)
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val selected = resolver.query(source, columns, null, null, null)?.use { cursor ->
            check(cursor.moveToFirst()) { "未找到文件" }
            val index = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (index >= 0 && !cursor.isNull(index)) {
                check(cursor.getLong(index) <= SharedFile.MAX_BYTES) { "文件超过 32 MiB" }
            }
            cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
        }
        val name = checkNotNull(selected) { "无法读取文件名" }
        SharedFile.checkName(name)
        checkNotNull(resolver.openInputStream(source)) { "无法打开文件" }.use {
            files.put(name, it, progress)
        }
        "已导入 ~/Share/$name"
    }

    fun exportDocument(run: Long, file: SharedFile, destination: Uri) = launch(run, "正在导出") { files, progress ->
        checkDocument(destination)
        // Validate the entire guest response before writing to the chosen document.
        val stage = File.createTempFile("outgoing-", ".part", context.cacheDir)
        try {
            stage.outputStream().use { files.get(file, it, progress) }
            currentCoroutineContext().ensureActive()
            checkNotNull(resolver.openOutputStream(destination, "wt")) { "无法写入选中的文件" }.use { out ->
                stage.inputStream().use { it.copyTo(out) }
            }
        } finally {
            stage.delete()
        }
        "已导出 ${file.name}"
    }

    private fun checkDocument(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT &&
            DocumentsContract.isDocumentUri(context, uri)) { "请使用系统文件选择器" }
    }

    private fun launch(
        run: Long, title: String, action: suspend (WorkspaceFiles, (Long) -> Unit) -> String?
    ) {
        val files = resolve(run) ?: return
        if (task?.isCompleted == false) return
        current.update { it.copy(working = title, bytes = 0, message = null, failed = false) }
        task = scope.launch {
            val job = currentCoroutineContext()[Job]!!
            try {
                val next = withContext(Dispatchers.IO) {
                    val message = action(files) { count ->
                        current.update { if (job.isActive) it.copy(bytes = count) else it }
                    }
                    currentCoroutineContext().ensureActive()
                    ExchangeState(items = files.list(), message = message)
                }
                if (resolve(run) === files) current.value = next
            } catch (failure: Exception) {
                val reason = when (failure) {
                    is CancellationException -> "已取消"
                    is IllegalArgumentException, is IllegalStateException -> failure.message ?: "文件操作失败"
                    is SecurityException -> "文件访问权限不足，请重新选择"
                    is ErrnoException -> when (failure.errno) {
                        OsConstants.ENOSPC -> "存储空间不足"
                        OsConstants.EACCES, OsConstants.EPERM -> "系统不允许访问这个文件"
                        OsConstants.ENOENT -> "文件已移动或删除，请刷新"
                        else -> "文件操作失败 · 错误码 ${failure.errno}"
                    }
                    is IOException -> "无法读写文件，请检查连接和可用空间"
                    else -> "文件操作失败，请刷新后重试"
                }
                if (task === job && resolve(run) === files) {
                    current.update { it.copy(working = null, message = reason, failed = failure !is CancellationException) }
                }
            }
        }
    }
}
