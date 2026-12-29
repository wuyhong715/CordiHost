package io.github.cordihost.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.cordihost.agent.AgentActivity
import io.github.cordihost.agent.FolderGrant
import io.github.cordihost.agent.FolderState
import io.github.cordihost.agent.McpHttpServer
import io.github.cordihost.host.*

@Composable
internal fun AgentScreen(
    host: HostController, state: HostState, back: () -> Unit, openWeb: (PreviewPort) -> Unit
) {
    val folders by host.agent.folders.state.collectAsStateWithLifecycle()
    val activity by host.agent.activity.collectAsStateWithLifecycle()
    val mcp by host.mcpServer.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var addWritable by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val uri = data?.data
        if (result.resultCode == Activity.RESULT_OK && data != null && uri != null) {
            host.addFolder(uri, data.flags, addWritable)
        }
    }
    AgentContent(
        state, folders, activity, mcp, back, host::enableBridge, host::enableExternalMcp, host::rotateExternalMcp, { writable ->
            addWritable = writable
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
            runCatching { picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(flags)) }.onFailure {
                Toast.makeText(context, "无法启动系统目录选择器", Toast.LENGTH_SHORT).show()
            }
        }, host::revokeFolder, host.agent::cancel, host::addPreview, host::removePreview, openWeb
    )
}

@Composable
internal fun AgentContent(
    state: HostState, folders: FolderState, activity: AgentActivity?, mcp: McpHttpServer.State,
    back: () -> Unit, enable: (Boolean) -> Unit, enableMcp: (Boolean) -> Unit,
    rotateMcp: (String) -> Unit, choose: (Boolean) -> Unit,
    revoke: (FolderGrant) -> Unit, cancel: () -> Unit,
    addPort: (Int, Int) -> Unit, removePort: (Int) -> Unit, openWeb: (PreviewPort) -> Unit
) {
    val context = LocalContext.current
    var writable by rememberSaveable { mutableStateOf(false) }
    var remove by rememberSaveable { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Glyph.Back, "返回", back)
            Text("Agent 与目录", color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(
            Modifier.widthIn(max = 620.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Section("外部 MCP") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Indicator(if (mcp.running) "仅本机回环地址" else "未运行",
                        if (mcp.running) Mint else TextMain, Modifier.weight(1f))
                    Switch(mcp.running, enableMcp, enabled = state.activeGuest,
                        modifier = Modifier.semantics { contentDescription = "开启外部 MCP" })
                }
                Hint(if (state.activeGuest)
                    "开启后，当前 Linux 会话可通过 URL 提供给同一台设备上的 Agent。停止会话或关闭开关会立即撤销。"
                    else "启动 PRoot 或 AVF Linux 会话后才能开启外部 MCP。")
                if (mcp.running) {
                    mcp.android?.let { endpoint ->
                        Column {
                            SelectionContainer {
                                Text("Android MCP\n${endpoint.url}\nBearer ${endpoint.token}",
                                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Mint)
                            }
                            Row {
                                TextButton({
                                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                                        ClipData.newPlainText("CordiHost Android MCP", endpoint.url + "\nBearer " + endpoint.token))
                                }) { Text("复制") }
                                TextButton({ rotateMcp(endpoint.path) }) { Text("重新生成") }
                            }
                        }
                    }
                    mcp.linux?.let { endpoint ->
                        Column {
                            SelectionContainer {
                                Text("Linux MCP\n${endpoint.url}\nBearer ${endpoint.token}",
                                    fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Mint)
                            }
                            Row {
                                TextButton({
                                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(
                                        ClipData.newPlainText("CordiHost Linux MCP", endpoint.url + "\nBearer " + endpoint.token))
                                }) { Text("复制") }
                                TextButton({ rotateMcp(endpoint.path) }) { Text("重新生成") }
                            }
                        }
                    }
                    Hint("URL 只监听 127.0.0.1。请将 URL 与 Bearer token 一起填入 MCP 客户端配置，不要分享给其他人。")
                }
            }
            Section("Android 工具") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Indicator(
                        if (state.bridgeEnabled) "本次会话已开启" else "本次会话访问",
                        if (state.bridgeEnabled) Mint else TextMain, Modifier.weight(1f)
                    )
                    Switch(state.bridgeEnabled, enable, enabled = state.bridgeAvailable,
                        modifier = Modifier.semantics { contentDescription = "允许本次会话访问 Android 工具" })
                }
                Hint(when {
                    state.activeGuest && !state.bridgeAvailable -> "此来宾没有工具接口。请先导出数据，再使用新版镜像。"
                    !state.bridgeAvailable -> "请先启动终端，再从底部的连接图标进入这里。可提前选择手机目录。"
                    else -> "开启后，当前环境中的程序可以访问下方目录。打开和分享内容前还要在手机确认。会话结束后自动关闭。"
                })
                activity?.let {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("cordi " + it.action + " · " + it.completed + " 个文件 · " + it.bytes / 1024 + " KiB",
                            color = Mint, modifier = Modifier.weight(1f), fontSize = 13.sp)
                        TextButton(cancel) { Text("取消请求") }
                    }
                }
            }
            Section("手机目录") {
                if (folders.grants.isEmpty()) Hint("选择项目文件夹后，Agent 可按别名读取目录。授权会保留到你移除它为止。")
                for (grant in folders.grants) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Mark(Glyph.Folder, tint = Mint)
                        Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
                            Text(grant.alias + "  ·  " + grant.label, color = TextMain, fontWeight = FontWeight.Medium)
                            Text(if (grant.writable) "读取和新建" else "只读", color = Muted, fontSize = 13.sp)
                        }
                        TextButton({ remove = grant.alias }) { Text("移除", color = Alert) }
                    }
                }
                if (folders.grants.isNotEmpty()) HorizontalDivider(color = Line)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("为新授权允许写入", color = TextMain)
                        Hint("只允许新建，不覆盖同名文件。")
                    }
                    Switch(writable, { writable = it },
                        Modifier.semantics { contentDescription = "允许在所选目录中新建文件" })
                }
                Button({ choose(writable) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp)) {
                    Mark(Glyph.Folder)
                    Spacer(Modifier.width(9.dp))
                    Text("选择手机目录")
                }
                folders.notice?.let { Hint(it) }
            }
            if (state.activeGuest) PreviewSection(state, addPort, removePort, openWeb)
            val alias = folders.grants.firstOrNull()?.alias ?: "d1"
            Section("在终端中使用") {
                Hint("用 cordi help 查看全部命令。在手机目录与工作区之间复制时，工作区路径相对于 ~/Share。")
                Commands("cordi dirs\ncordi ls $alias\ncordi pull $alias/project\ncordi share result.zip")
                Hint("MCP 客户端可使用标准输入输出，命令为 cordi，参数为 mcp。")
                Commands("cordi mcp")
            }
            Spacer(Modifier.height(20.dp))
        }
    }
    folders.grants.firstOrNull { it.alias == remove }?.let { grant ->
        AlertDialog(onDismissRequest = { remove = null },
            title = { Text("移除 " + grant.alias + " 的授权？") },
            text = { Text("将取消当前 Agent 请求。已复制的文件会保留。") },
            dismissButton = { TextButton({ remove = null }) { Text("取消") } },
            confirmButton = { TextButton({ revoke(grant); remove = null }) { Text("移除", color = Alert) } }
        )
    }
}

@Composable
internal fun Hint(text: String) {
    Text(text, color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
}

@Composable
private fun Commands(text: String) {
    SelectionContainer {
        Text(text, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = Mint,
            modifier = Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(12.dp)).padding(13.dp))
    }
}

@Composable
internal fun RequestDialogs(
    state: HostState, host: HostController, share: IncomingShare?, consumed: () -> Unit, terminal: () -> Unit
) {
    val activity by host.agent.activity.collectAsStateWithLifecycle()
    val prompt = activity?.prompt
    if (prompt != null && state.bridgeEnabled) {
        val deny = { host.agent.answer(prompt.id, false) }
        AlertDialog(
            onDismissRequest = deny, title = { Text(prompt.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Hint("当前会话的程序发起了请求。确认以下内容后继续。")
                    SelectionContainer {
                        Text(prompt.summary, fontSize = 14.sp,
                            modifier = Modifier.heightIn(max = 270.dp).verticalScroll(rememberScrollState()))
                    }
                }
            },
            dismissButton = { TextButton(deny) { Text("拒绝") } },
            confirmButton = { TextButton({ host.agent.answer(prompt.id, true) }) { Text("允许本次") } }
        )
        return
    }
    if (share != null) {
        val exchange by host.exchange.state.collectAsStateWithLifecycle()
        val ready = host.activeFiles != null
        val workspace = if (state.activeGuest) "Debian" else "本机"
        var textName by rememberSaveable(share) { mutableStateOf("") }
        val validName = textName.isBlank() || runCatching { textFileName(textName) }.isSuccess
        AlertDialog(onDismissRequest = consumed, title = { Text("导入其他应用的分享？") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(share.text?.let { "文本将保存为 .txt 文件\n\n" + it.take(250) }
                        ?: ("共 " + share.documents.size + " 个文件"))
                    if (share.text != null) {
                        OutlinedTextField(textName, { textName = it.take(256) },
                            label = { Text("文件名（可选）") }, placeholder = { Text("留空自动命名") },
                            singleLine = true, isError = !validName, modifier = Modifier.fillMaxWidth())
                        if (!validName) Text("文件名无效或过长，请勿包含路径。", color = Alert)
                    }
                    Hint(when {
                        exchange.working != null -> "请等待上一次文件操作结束。"
                        ready -> "导入到 $workspace 工作区的 ~/Share，不会执行文件或文本。"
                        state.busy -> "等待会话的文件接口就绪。"
                        else -> "先启动当前选择的环境，再确认是否导入。"
                    })
                }
            },
            dismissButton = { TextButton(consumed) { Text("取消") } },
            confirmButton = {
                TextButton({
                    if (!ready) host.start()
                    else if (host.exchange.importIncoming(state.runId, share, textName)) {
                        consumed()
                        terminal()
                    }
                }, enabled = validName && ((ready && exchange.working == null) || (!state.busy && state.selection != null))) {
                    Text(if (ready) "导入" else "启动环境")
                }
            }
        )
    }
}
