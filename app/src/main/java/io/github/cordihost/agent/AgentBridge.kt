package io.github.cordihost.agent

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.cordihost.MainActivity
import io.github.cordihost.host.HostState
import io.github.cordihost.host.PreviewPort
import io.github.cordihost.host.RuntimePolicy
import io.github.cordihost.terminal.NetworkUsage
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

internal data class AgentPrompt(val id: Long, val title: String, val summary: String)
internal data class AgentActivity(
    val action: String,
    val completed: Int = 0,
    val bytes: Long = 0,
    val prompt: AgentPrompt? = null
)

internal fun checkedWebLink(value: String): String {
    val uri = runCatching { URI(value) }.getOrNull()
    require(value.length in 9..2048 && uri != null && uri.scheme.equals("https", true) &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port in -1..65535 && uri.port != 0 &&
        '\\' !in value && value.none { Character.getType(it) == Character.FORMAT.toInt() }) {
        "请提供不含账号或密码的 HTTPS 链接"
    }
    return uri.toASCIIString()
}

/** All tools enter via the same policy, independently of the transport. A
 * pending consent is durable across rotation and never replayed after a tap. */
internal class AgentBridge(
    private val context: Context,
    private val state: () -> HostState,
    private val files: () -> WorkspaceFiles?,
    private val foreground: () -> Boolean,
    private val networkUsage: () -> NetworkUsage?,
    private val preview: suspend (Int) -> PreviewPort
) {
    val folders = AndroidFolders(context)
    private val current = MutableStateFlow<AgentActivity?>(null)
    val activity = current.asStateFlow()
    private val ids = AtomicLong()
    private val running = AtomicReference<Job?>()
    private val prompt = AtomicReference<Pair<Long, CompletableDeferred<Boolean>>?>()

    fun protocol(run: Long) = AgentProtocol { name, args ->
        val live = state()
        check(live.runId == run && live.bridgeAvailable) { "会话尚未就绪或已结束" }
        if (name == "status") {
            JSONObject().put("agentEnabled", live.bridgeEnabled)
                .put("backend", live.backend?.name)
                .put("androidApi", Build.VERSION.SDK_INT)
                .put("phoneMemoryMiB", live.deviceMemoryMiB)
                .put("freeBytes", context.filesDir.usableSpace)
                .put("network", when {
                    !live.activeGuest -> "ANDROID"
                    live.publicNetwork -> "INTERNET"
                    live.online -> "HTTPS"
                    else -> "OFFLINE"
                })
                .put("preview", live.previewAvailable)
                .put("share", "~/Share")
                .apply {
                    if (live.activeGuest) {
                        put("requestedNetwork", live.networkMode.name)
                        put("matchHostCpu", live.processorCount == RuntimePolicy.MATCH_HOST)
                        if (live.processorCount > 0) put("requestedCpuCount", live.processorCount)
                        put("guestMemoryMiB", live.memory)
                        put("diskGiB", live.installedGiB)
                        put("desktopApps", live.workstation)
                        if (live.publicNetwork) put("systemDns", "198.18.0.2")
                        networkUsage()?.let { usage ->
                            put("publicTraffic", JSONObject().put("receivedBytes", usage.received)
                                .put("sentBytes", usage.sent).put("systemDnsQueries", usage.dnsQueries))
                        }
                        if (live.bridgeEnabled) put("previews", JSONArray().apply {
                            for (rule in live.previews) put(JSONObject().put("guestPort", rule.guest).put("url", rule.url))
                        })
                    }
                }
        } else {
            guarded(run, name, args)
        }
    }

    private suspend fun guarded(run: Long, command: String, args: Map<String, String>) = supervisorScope {
        val work = async(start = CoroutineStart.LAZY) {
            check(state().let { it.runId == run && it.bridgeAvailable && it.bridgeEnabled }) {
                "请在 CordiHost 的 Agent 设置中开启本次会话的访问权限"
            }
            current.value = AgentActivity(command)
            perform(command, args)
        }
        if (!running.compareAndSet(null, work)) {
            work.cancel()
            error("已有请求正在处理，请稍后重试")
        }
        try {
            work.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            error("用户已取消请求或关闭访问")
        } finally {
            prompt.getAndSet(null)?.second?.cancel()
            current.value = null
            running.compareAndSet(work, null)
        }
    }

    fun cancel() {
        running.get()?.cancel()
    }

    fun answer(id: Long, allow: Boolean) {
        val pending = prompt.get() ?: return
        if (pending.first == id && prompt.compareAndSet(pending, null)) {
            pending.second.complete(allow && foreground())
        }
    }

    private suspend fun confirm(title: String, summary: String) {
        val request = AgentPrompt(ids.incrementAndGet(), title, summary)
        val result = CompletableDeferred<Boolean>()
        val pending = request.id to result
        check(prompt.compareAndSet(null, pending))
        current.update { it?.copy(prompt = request) }
        try {
            val allowed = withTimeoutOrNull(120000) { result.await() }
            check(allowed == true) { if (allowed == null) "手机确认已超时" else "用户拒绝了此请求" }
            currentCoroutineContext().ensureActive()
        } finally {
            prompt.compareAndSet(pending, null)
            current.update { it?.copy(prompt = null) }
        }
    }

    private suspend fun perform(command: String, args: Map<String, String>): JSONObject {
        val workspace = checkNotNull(files()) { "请在支持文件交换的会话中调用" }
        val remote = args["remote"].orEmpty()
        val local = args["local"].orEmpty()
        val result = JSONObject()
        var last = 0L
        val count = TransferCount { done, bytes ->
            val now = SystemClock.elapsedRealtime()
            if (now - last >= 100) {
                last = now
                current.update { it?.copy(completed = done, bytes = bytes) }
            }
        }
        when (command) {
            "dirs" -> return result.put("directories", folders.list())
            "open", "share" -> return sendFile(workspace, local, command == "open", count)
            "send" -> {
                val text = args.getValue("text")
                require(text.isNotBlank() && text.toByteArray().size <= 24576) { "请提供 24 KiB 内的分享文本" }
                confirm("通过其他应用分享文本？", text)
                launchChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text))
                return result.put("chooserOpened", true)
            }
            "url" -> {
                val url = checkedWebLink(args.getValue("url"))
                confirm("打开外部链接？", url)
                launchChooser(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                return result.put("chooserOpened", true)
            }
            "preview" -> {
                val port = args.getValue("port").toIntOrNull()
                require(port != null && port in 1..65535) { "无效的端口号" }
                check(state().previewAvailable) { "当前会话不支持来宾预览" }
                confirm("预览 Debian 服务？", "将来宾 127.0.0.1 端口 $port 映射到手机本机，并在浏览器中打开。手机上的其他应用也可访问该端口，可在端口设置中关闭。")
                val rule = preview(port)
                launchChooser(Intent(Intent.ACTION_VIEW, rule.url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                return result.put("url", rule.url)
            }
        }

        val (tree, path) = folders.resolve(remote, command in setOf("write", "push", "mkdir"))
        return when (command) {
            "ls" -> {
                val entries = tree.page(tree.find(path), args["after"].orEmpty())
                result.put("items", JSONArray().apply {
                    for (entry in entries) put(JSONObject().put("name", entry.name)
                        .put("directory", entry.directory).put("bytes", entry.bytes))
                })
                if (entries.size == 64) result.put("next", entries.last().name)
                result
            }
            "read" -> result.put("text", tree.text(tree.find(path)))
            "write" -> {
                val text = args.getValue("text")
                require(text.toByteArray().size <= 24576) { "超过 24 KiB 请用 cordi push" }
                tree.write(path, text)
                result.put("created", remote)
            }
            "mkdir" -> {
                tree.createFolder(path)
                result.put("created", remote)
            }
            "pull" -> {
                val source = tree.find(path)
                val dest = args["local"] ?: source.name
                tree.pull(source, dest, workspace, count)
                count.result().put("path", "~/Share/$dest")
            }
            "push" -> {
                tree.push(local, path, workspace, count)
                count.result().put("path", remote)
            }
            else -> error("不支持的工具")
        }
    }

    private suspend fun sendFile(workspace: WorkspaceFiles, local: String, view: Boolean, count: TransferCount): JSONObject {
        val item = workspace.find(local)
        check(!item.directory) { "应用间分享仅支持单个文件，请先打包目录" }
        confirm(if (view) "用其他应用打开文件？" else "分享文件给其他应用？",
            "~/Share/$local\n" + item.bytes + " 字节\n只向所选应用提供此文件副本的临时读取权限。")
        val cache = File(context.cacheDir, "agent-out")
        cache.mkdir()
        check(Files.isDirectory(cache.toPath(), NOFOLLOW_LINKS)) { "分享缓存目录不可用" }
        // Only generated, short-lived copies are exposed by FileProvider.
        val expiry = System.currentTimeMillis() - 24L * 3600 * 1000
        cache.listFiles()?.filter { it.lastModified() < expiry }?.forEach(::removeCopy)
        check(item.bytes <= cache.usableSpace) { "手机缓存空间不足" }
        val dir = File(cache, UUID.randomUUID().toString())
        check(dir.mkdir())
        try {
            val copy = File(dir, item.name)
            Files.newOutputStream(copy.toPath(), CREATE_NEW).use { output ->
                workspace.get(item, output, local.substringBeforeLast('/', "")) { count.progress(it) }
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".handoff", copy)
            val mime = mediaType(item.name)
            val intent = if (view) Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                else Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            intent.clipData = ClipData.newRawUri(item.name, uri)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            launchChooser(intent)
            return JSONObject().put("chooserOpened", true)
        } catch (failure: Exception) {
            removeCopy(dir)
            throw failure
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

    private suspend fun launchChooser(intent: Intent) = withContext(Dispatchers.Main.immediate) {
        check(foreground() && state().bridgeEnabled) { "请将 CordiHost 保持在前台" }
        val chooser = Intent.createChooser(intent, "选择应用").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.action == Intent.ACTION_SEND) {
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        }
        context.startActivity(chooser)
    }
}
