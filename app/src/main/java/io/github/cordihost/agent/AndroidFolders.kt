package io.github.cordihost.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import androidx.core.content.edit
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.terminal.WorkspaceFiles
import io.github.cordihost.terminal.checkLength
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class FolderGrant(val alias: String, val label: String, val writable: Boolean, val uri: Uri)
internal data class FolderState(val grants: List<FolderGrant> = emptyList(), val notice: String? = null)
private const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
private const val WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** Stores picker grants, not file paths. A command can only address an existing alias.
 * Changes are serialized on the host IO dispatcher. */
internal class AndroidFolders(context: Context) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("directories", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(FolderState(load()))
    val state = current.asStateFlow()

    private fun load(): List<FolderGrant> = runCatching {
        val saved = JSONArray(prefs.getString("trees", "[]"))
        List(saved.length()) { i ->
            val item = saved.getJSONObject(i)
            FolderGrant(item.getString("alias"), item.getString("label"), item.getBoolean("write"),
                Uri.parse(item.getString("uri")))
        }
    }.getOrDefault(emptyList())

    private fun save(grants: List<FolderGrant>, notice: String) {
        val saved = JSONArray()
        grants.forEach { grant ->
            saved.put(JSONObject().put("alias", grant.alias).put("label", grant.label)
                .put("write", grant.writable).put("uri", grant.uri.toString()))
        }
        prefs.edit { putString("trees", saved.toString()) }
        current.value = FolderState(grants, notice)
    }

    @Synchronized
    fun register(uri: Uri, returnedFlags: Int, writable: Boolean) {
        val grants = current.value.grants
        try {
            check(uri.scheme == "content" && DocumentsContract.isTreeUri(uri))
            val root = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
            val label = resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE),
                null, null, null)?.use {
                check(it.moveToFirst() && it.getString(1) == Document.MIME_TYPE_DIR)
                it.getString(0)
            } ?: error("未找到目录")
            SharedFile.checkName(label)
            val write = writable && returnedFlags and WRITE != 0
            val existing = grants.find { it.uri == uri }
            val next = if (existing == null) prefs.getInt("next", 1) else 0
            val alias = existing?.alias ?: "d$next"
            val wanted = if (write) READ or WRITE else READ
            check(returnedFlags and READ != 0)
            resolver.takePersistableUriPermission(uri, wanted)
            if (!write && existing?.writable == true) resolver.releasePersistableUriPermission(uri, WRITE)
            if (existing == null) prefs.edit { putInt("next", next + 1) }
            val updated = grants.filterNot { it.uri == uri } + FolderGrant(alias, label, write, uri)
            save(updated, if (writable && !write) "目标仅支持读取，已添加为只读目录" else "已授权 $alias · $label")
        } catch (_: Exception) {
            current.value = FolderState(grants, "无法保存目录访问权限，请换一个系统支持的目录")
        }
    }

    @Synchronized
    fun revoke(grant: FolderGrant) {
        val kept = current.value.grants.filterNot { it == grant }
        runCatching { resolver.releasePersistableUriPermission(grant.uri, READ or WRITE) }
        save(kept, "已移除目录授权")
    }

    fun list(): JSONArray = JSONArray().apply {
        for (grant in current.value.grants) {
            put(JSONObject().put("alias", grant.alias).put("name", grant.label).put("writable", grant.writable))
        }
    }

    fun resolve(relative: String, writing: Boolean): Pair<DocumentTree, String> {
        val parts = SharedFile.path(relative)
        val grant = current.value.grants.firstOrNull { it.alias == parts.first() }
            ?: error("请先在 Agent 设置中授权目录，用 cordi dirs 查看别名")
        check(!writing || grant.writable) { "目录为只读，若要新建文件，请在手机上重新选择并允许写入" }
        check(resolver.persistedUriPermissions.any {
            it.uri == grant.uri && it.isReadPermission && (!writing || it.isWritePermission)
        }) { "目录授权已失效，请重新选择" }
        return DocumentTree(resolver, grant) { check(grant in current.value.grants) { "目录已断开" } } to
            parts.drop(1).joinToString("/")
    }
}

internal fun mediaType(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

internal data class PhoneFile(
    val uri: Uri, val name: String, val directory: Boolean, val bytes: Long?,
    val newDirectory: Boolean = false
)

/** Resolve names from child cursors. Document IDs are opaque and only come from
 * the picked provider. Never concatenate a user path onto a content URI. */
internal class DocumentTree(
    private val resolver: android.content.ContentResolver,
    private val grant: FolderGrant,
    private val validate: () -> Unit
) {
    private fun document(id: String) = DocumentsContract.buildDocumentUriUsingTree(grant.uri, id)
    private val root = PhoneFile(document(DocumentsContract.getTreeDocumentId(grant.uri)), grant.label, true, null)

    private suspend fun walk(parent: PhoneFile, visit: (PhoneFile) -> Unit) {
        validate()
        check(parent.directory) { "路径中包含普通文件" }
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(grant.uri,
            DocumentsContract.getDocumentId(parent.uri))
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        val task = currentCoroutineContext()
        val cursor = checkNotNull(resolver.query(uri, columns, null, null, null)) { "无法列出目录" }
        cursor.use {
            while (it.moveToNext()) {
                task.ensureActive()
                val name = it.getString(1) ?: continue
                runCatching { SharedFile.checkName(name) }.getOrNull() ?: continue
                val dir = it.getString(2) == Document.MIME_TYPE_DIR
                val bytes = if (it.isNull(3) || dir) null else it.getLong(3).takeIf { length -> length >= 0 }
                visit(PhoneFile(document(it.getString(0)), name, dir, bytes))
            }
        }
    }

    private suspend fun child(parent: PhoneFile, name: String): PhoneFile? {
        var match: PhoneFile? = null
        walk(parent) { entry ->
            if (entry.name == name) {
                check(match == null) { "目录含多个同名条目，请先重命名" }
                match = entry
            }
        }
        return match
    }

    suspend fun find(relative: String): PhoneFile {
        var here = root
        for (part in SharedFile.path(relative, root = true)) {
            here = checkNotNull(child(here, part)) { "手机目录中未找到文件" }
        }
        return here
    }

    suspend fun page(folder: PhoneFile, after: String): List<PhoneFile> {
        if (after.isNotEmpty()) SharedFile.checkName(after)
        val batch = sortedMapOf<String, PhoneFile>()
        walk(folder) { entry ->
            if (entry.name > after && (batch.size < SharedFile.PAGE || entry.name <= batch.lastKey())) {
                check(batch.put(entry.name, entry) == null) { "目录含多个同名条目，请先重命名" }
                if (batch.size > SharedFile.PAGE) batch.remove(batch.lastKey())
            }
        }
        return batch.values.toList()
    }

    private suspend fun create(parent: PhoneFile, name: String, directory: Boolean): PhoneFile {
        check(grant.writable) { "目录为只读" }
        SharedFile.checkName(name)
        // Nested destinations of a recursive push are always newly created.
        // Re-querying every sibling for each child makes a wide tree quadratic.
        if (!parent.newDirectory) check(child(parent, name) == null) { "目标已存在，请指定新名称" }
        currentCoroutineContext().ensureActive()
        validate()
        val mime = if (directory) Document.MIME_TYPE_DIR else mediaType(name)
        val uri = checkNotNull(DocumentsContract.createDocument(resolver, parent.uri, mime, name)) { "无法创建文件" }
        check(uri != parent.uri && uri.scheme == "content" &&
            uri.authority == grant.uri.authority && DocumentsContract.isTreeUri(uri) &&
            DocumentsContract.getTreeDocumentId(grant.uri) == DocumentsContract.getTreeDocumentId(uri)) {
            "文件提供方返回了无效位置"
        }
        // SAF providers may uniquify a name after a concurrent create or
        // change its extension. Do not report a different project as success.
        val actual = resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
        if (actual != name) {
            if (!directory) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
            error("目标文件名冲突或被系统更改，请检查目录并重试")
        }
        return PhoneFile(uri, name, directory, null, newDirectory = directory)
    }

    private suspend fun parent(relative: String): PhoneFile {
        SharedFile.path(relative)
        return find(relative.substringBeforeLast('/', ""))
    }

    suspend fun createFolder(relative: String) {
        create(parent(relative), relative.substringAfterLast('/'), true)
    }

    private fun input(file: PhoneFile): InputStream {
        validate()
        check(!file.directory) { "请选择普通文件" }
        return checkNotNull(resolver.openInputStream(file.uri)) { "无法读取手机文件" }
    }

    fun text(file: PhoneFile): String = input(file).use { data ->
        val bytes = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = data.read(buf)
            if (n < 0) break
            check(n > 0 && bytes.size() + n <= 24576) { "请用 cordi pull 读取较大文件" }
            bytes.write(buf, 0, n)
        }
        try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                .also { check('\u0000' !in it) { "二进制文件请用 cordi pull" } }
        } catch (_: java.nio.charset.CharacterCodingException) {
            error("仅支持 UTF-8 文本，其他文件请用 cordi pull")
        }
    }

    private suspend fun publish(parent: PhoneFile, name: String, write: suspend (OutputStream) -> Unit) {
        val created = create(parent, name, false)
        try {
            checkNotNull(resolver.openOutputStream(created.uri, "w")) { "无法写入手机文件" }.use {
                write(it)
                currentCoroutineContext().ensureActive()
            }
        } catch (error: Exception) {
            // Only an object created in this operation is eligible for cleanup.
            runCatching { DocumentsContract.deleteDocument(resolver, created.uri) }
            throw error
        }
    }

    suspend fun write(relative: String, text: String) = publish(parent(relative), relative.substringAfterLast('/')) {
        it.write(text.toByteArray())
    }

    suspend fun pull(file: PhoneFile, local: String, files: WorkspaceFiles, count: TransferCount) {
        SharedFile.path(local)
        currentCoroutineContext().ensureActive()
        if (!file.directory) {
            input(file).use { data -> files.put(local, data.checkLength(file.bytes)) { count.progress(it) } }
            count.complete()
            return
        }
        files.mkdir(local)
        count.folders++
        var after = ""
        do {
            val entries = page(file, after)
            for (entry in entries) pull(entry, SharedFile.join(local, entry.name), files, count)
            if (entries.size < SharedFile.PAGE) return
            after = entries.last().name
        } while (true)
    }

    suspend fun push(local: String, remote: String, files: WorkspaceFiles, count: TransferCount) {
        val source = files.find(local)
        send(source, local.substringBeforeLast('/', ""), parent(remote), remote.substringAfterLast('/'), files, count)
    }

    private suspend fun send(
        file: SharedFile, folder: String, parent: PhoneFile, name: String, files: WorkspaceFiles, count: TransferCount
    ) {
        currentCoroutineContext().ensureActive()
        if (!file.directory) {
            publish(parent, name) { out -> files.get(file, out, folder) { count.progress(it) } }
            count.complete()
            return
        }
        val created = create(parent, name, true)
        count.folders++
        val path = SharedFile.join(folder, file.name)
        var cursor = ""
        do {
            val entries = files.list(path, cursor)
            for (entry in entries) send(entry, path, created, entry.name, files, count)
            if (entries.size < SharedFile.PAGE) return
            check(entries.last().name != cursor)
            cursor = entries.last().name
        } while (true)
    }
}

internal class TransferCount(private val update: (Int, Long) -> Unit) {
    private var bytes = 0L
    private var offset = 0L
    private var files = 0
    var folders = 0
    fun progress(current: Long) {
        offset = current
        update(files, bytes + offset)
    }
    fun complete() {
        bytes += offset
        offset = 0
        files++
        update(files, bytes)
    }
    fun result(): JSONObject = JSONObject().put("files", files).put("directories", folders).put("bytes", bytes)
}
