package io.github.cordihost.ui

import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.*
import io.github.cordihost.terminal.ConsoleView
import io.github.cordihost.terminal.TerminalTabsState
import io.github.cordihost.terminal.terminalShortcut
import kotlinx.coroutines.delay

@Composable
internal fun TerminalPanel(
    state: HostState, host: HostController, back: () -> Unit, showDesktop: () -> Unit,
    stop: () -> Unit, showAgent: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val keyboard = LocalSoftwareKeyboardController.current
    val tabs by host.tabs.collectAsStateWithLifecycle()
    val history = tabs.history
    var console by remember(history) { mutableStateOf<ConsoleView?>(null) }
    // Clipboard contents never enter saved instance state or a different tab.
    var paste by remember(history) { mutableStateOf<String?>(null) }
    var closing by rememberSaveable(state.runId, tabs.selectedId) { mutableStateOf<Int?>(null) }
    val active = state.phase == Phase.ACTIVE
    val showTabs = active && tabs.supported
    val hasTerminal = tabs.selectedId != null
    val requestClose = { closing = tabs.selectedId }
    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        showTabs && host.terminalShortcut(event.nativeKeyEvent, history)
    }) {
        // Keep all the controls on one row on wide, low-height windows.
        val inline = showTabs && maxWidth >= 600.dp
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(Glyph.Back, "返回工作区", { keyboard?.hide(); back() })
                Box(Modifier.weight(1f)) {
                    if (inline) TabStrip(tabs, host, requestClose)
                    else Indicator(
                        if (state.backend == Backend.NATIVE) "本机终端" else "Debian 13",
                        if (active) Mint else Muted
                    )
                }
                if (active && host.activeFiles != null) {
                    FileAction(host.exchange, state.runId, host.activeFiles?.modern == true)
                }
                if (state.activeGuest) IconAction(Glyph.Desktop, "图形桌面", { keyboard?.hide(); showDesktop() })
                if (active && hasTerminal) IconAction(Glyph.Keyboard, "显示键盘", { console?.keyboard() })
                if (state.busy && (state.phase != Phase.STOPPING || state.ableToForceStop)) {
                    IconAction(Glyph.Stop, "停止会话", stop, tint = Alert)
                }
            }
            if (showTabs && !inline) TabStrip(tabs, host, requestClose)
            HorizontalDivider(color = Line)
            if (state.fallback != null) {
                Text("AVF 启动失败，已切换到本机终端。点此返回工作区查看。", fontSize = 13.sp, color = Warm,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = back).padding(12.dp))
            }
            tabs.warning?.let {
                Text(it, fontSize = 14.sp, color = Warm,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = host::clearTerminalWarning).padding(12.dp))
            }
            if (showTabs && state.activeGuest && !hasTerminal) {
                Column(Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center) {
                    Mark(Glyph.Terminal, Modifier.size(32.dp), Mint)
                    Text("终端已关闭，Debian 仍在运行", Modifier.padding(16.dp), color = Muted)
                    Button(host::newTerminal, enabled = tabs.canOpen) { Text("打开新终端") }
                }
            } else key(history) {
                AndroidView(
                    factory = { ConsoleView(it, host, history).also { view -> console = view } },
                    modifier = Modifier.fillMaxWidth().weight(1f).semantics { contentDescription = "终端视图" },
                    onRelease = { console = null; it.destroy() }
                )
                LaunchedEffect(lifecycle, console) {
                    val view = console ?: return@LaunchedEffect
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        while (true) {
                            view.pump()
                            delay(24)
                        }
                    }
                }
            }
            if (active) {
                Row(
                    Modifier.fillMaxWidth().background(Surface).horizontalScroll(rememberScrollState())
                        .padding(vertical = 4.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (state.bridgeAvailable) {
                        IconAction(Glyph.Link, "Agent 与目录", { keyboard?.hide(); showAgent() },
                            tint = if (state.bridgeEnabled) Mint else Muted)
                    }
                    if (hasTerminal) {
                        IconAction(Glyph.Paste, "粘贴", {
                            val clipboard = context.getSystemService(ClipboardManager::class.java)
                            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                            if (text.isNullOrEmpty() || text.length > 65536) {
                                Toast.makeText(context, "剪贴板没有可用的短文本", Toast.LENGTH_SHORT).show()
                            } else if (text.any { it.code < 32 || it.code == 127 }) paste = text
                            else host.keys(text, history)
                        }, tint = Mint)
                        for ((label, data) in quickKeys) QuickKey(label) { host.keys(data, history) }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().background(Surface).padding(horizontal = 15.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(state.error ?: if (state.busy) state.progress else "会话已结束", Modifier.weight(1f),
                        color = if (state.error == null) Muted else Alert, fontSize = 14.sp)
                    TextButton(onClick = back) { Text("返回工作区") }
                }
            }
        }
    }
    closing?.takeIf { showTabs && it == tabs.selectedId }?.let { id ->
        val lastLocal = state.backend == Backend.NATIVE && tabs.items.size == 1
        AlertDialog(
            onDismissRequest = { closing = null },
            title = { Text("关闭终端 $id？") },
            text = {
                Text(when {
                    lastLocal -> "这是最后一个本机终端，关闭后会结束本次会话。请先保存正在编辑的文件。"
                    state.activeGuest -> "此终端的前台任务会结束。桌面和其他终端继续运行。"
                    else -> "此终端的前台任务会结束，其他终端继续运行。"
                })
            },
            confirmButton = {
                TextButton({ closing = null; host.closeTerminal(id) }) { Text("关闭终端", color = Alert) }
            },
            dismissButton = { TextButton({ closing = null }) { Text("取消") } }
        )
    }
    paste?.takeIf { active && hasTerminal }?.let { value ->
        AlertDialog(
            onDismissRequest = { paste = null },
            title = { Text("粘贴到终端？") },
            text = { Text("文本含换行或控制字符，可能直接执行命令。\n\n" + value.take(350)) },
            confirmButton = { TextButton({ host.keys(value, history); paste = null }) { Text("确认粘贴") } },
            dismissButton = { TextButton({ paste = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun TabStrip(tabs: TerminalTabsState, host: HostController, requestClose: () -> Unit) {
    val scroll = rememberLazyListState()
    LaunchedEffect(tabs.items, tabs.selectedId) {
        val index = tabs.items.indexOf(tabs.selectedId ?: return@LaunchedEffect)
        if (index >= 0) {
            val layout = scroll.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
            if (item == null || item.offset < 0 || item.offset + item.size > layout.viewportEndOffset) {
                scroll.scrollToItem(index)
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LazyRow(Modifier.weight(1f).selectableGroup(), state = scroll) {
            items(tabs.items, key = { it }) { id ->
                val selected = id == tabs.selectedId
                val unread = id in tabs.unread
                Row(
                    Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                        .selectable(selected, role = Role.Tab, enabled = !tabs.opening && tabs.closing == null) {
                            host.selectTerminal(id)
                        }.padding(vertical = 6.dp, horizontal = 3.dp)
                        .background(if (selected) Color(0xFF234139) else Color.Transparent, RoundedCornerShape(10.dp))
                        .padding(horizontal = 13.dp, vertical = 8.dp)
                        .semantics { if (unread) stateDescription = "有新输出" },
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (unread) Canvas(Modifier.size(7.dp)) { drawCircle(Mint) }
                    else Mark(Glyph.Terminal, Modifier.size(15.dp), if (selected) Mint else Muted)
                    Text("终端 $id", color = if (selected) Mint else Muted, fontWeight = FontWeight.Medium,
                        fontSize = 14.sp, maxLines = 1)
                }
            }
        }
        TabAction(false, tabs.canOpen, tabs.opening, host::newTerminal)
        if (tabs.items.isNotEmpty()) TabAction(true, !tabs.opening && tabs.closing == null,
            tabs.closing != null, requestClose)
    }
}

@Composable
private fun TabAction(close: Boolean, enabled: Boolean, loading: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled, modifier = Modifier.semantics {
        contentDescription = if (close) "关闭当前终端" else "新建终端"
    }) {
        if (loading) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
        else Canvas(Modifier.size(20.dp)) {
            val ink = if (!enabled) Line else if (close) Muted else Mint
            val x = size.width * (if (close) 0.28f else 0.39f)
            val y = if (close) x else 0f
            val a = Offset(x, y)
            val b = Offset(-y, x)
            drawLine(ink, center - a, center + a, 1.8.dp.toPx(), StrokeCap.Round)
            drawLine(ink, center - b, center + b, 1.8.dp.toPx(), StrokeCap.Round)
        }
    }
}

private val quickKeys = listOf(
    "Esc" to "\u001b", "Tab" to "\t", "^C" to "\u0003", "↑" to "\u001b[A", "↓" to "\u001b[B",
    "←" to "\u001b[D", "→" to "\u001b[C", "^D" to "\u0004", "^L" to "\u000c", "^Z" to "\u001a",
    "^A" to "\u0001", "^E" to "\u0005", "^R" to "\u0012", "^X" to "\u0018", "^O" to "\u000f",
    "Home" to "\u001b[H", "End" to "\u001b[F"
)

@Composable
private fun QuickKey(text: String, tap: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFF252E32))
            .clickable(onClick = tap).heightIn(min = 46.dp).widthIn(min = 45.dp).padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = TextMain) }
}
