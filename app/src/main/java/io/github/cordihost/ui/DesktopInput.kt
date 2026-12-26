package io.github.cordihost.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.cordihost.host.HostController
import io.github.cordihost.host.validDesktopText
import kotlinx.coroutines.launch

@Composable
internal fun DesktopInput(host: HostController, modern: Boolean, run: Long, compact: Boolean) {
    val context = LocalContext.current
    var value by rememberSaveable(run) { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun send(submit: Boolean) {
        if (host.sendDesktopText(value, submit)) {
            value = ""
        } else {
            Toast.makeText(context, if (modern) "发送失败，请检查桌面连接"
                else "旧镜像每次只能输入 128 个英文字符", Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(focus) {
        focus.requestFocus()
        keyboard?.show()
    }
    Column(Modifier.fillMaxWidth().background(Surface)) {
        if (!compact) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((name, key) in listOf("Esc" to "Escape", "Tab" to "Tab", "←" to "Left", "→" to "Right",
                    "↑" to "Up", "↓" to "Down", "Del" to "Delete")) {
                    DesktopButton(name) { host.desktopInput("key $key") }
                }
                if (modern) {
                    for ((name, keys) in listOf("Ctrl+C" to "2 c", "Ctrl+V" to "2 v", "Ctrl+S" to "2 s",
                        "Ctrl+Z" to "2 z", "Ctrl+A" to "2 a", "Alt+Tab" to "4 Tab", "Alt+F4" to "4 F4")) {
                        DesktopButton(name) { host.desktopInput("chord $keys") }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(
                value, { text ->
                    if (validDesktopText(text)) value = text
                    else Toast.makeText(context, "每次最多发送 8 KiB 文本", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f).focusRequester(focus), singleLine = true,
                placeholder = { Text(if (modern) "输入文本" else "英文输入", maxLines = 1) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSend = { send(false) })
            )
            DesktopButton("发送") { send(false) }
            DesktopButton("⌫") {
                if (value.isNotEmpty()) value = value.substring(0, value.offsetByCodePoints(value.length, -1))
                else host.desktopInput("key BackSpace")
            }
            DesktopButton("↵") { send(true) }
        }
    }
}

@Composable
private fun DesktopButton(label: String, action: () -> Unit) {
    TextButton(action, contentPadding = PaddingValues(horizontal = 8.dp),
        modifier = Modifier.defaultMinSize(minWidth = 48.dp).heightIn(min = 44.dp),
        shape = RoundedCornerShape(10.dp), colors = ButtonDefaults.textButtonColors(containerColor = Ink)) {
        Text(label, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
    }
}

private data class ClipboardPreview(val text: String, val toPhone: Boolean)

/** Clipboard access happens only on a button press. Discard previews and
 * pending requests on pause. Never feed text to another session automatically. */
@Composable
internal fun DesktopClipboard(host: HostController, run: Long, close: () -> Unit) {
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(ClipboardManager::class.java) }
    var preview by remember(run) { mutableStateOf<ClipboardPreview?>(null) }
    var waiting by remember(run) { mutableStateOf(false) }
    var problem by remember(run) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        preview = null
        close()
    }
    val current = preview
    fun inspect(text: String?, toPhone: Boolean) {
        if (text.isNullOrEmpty() || !validDesktopText(text)) {
            problem = "没有可用的普通文本，单次最多传输 8 KiB。"
        } else {
            preview = ClipboardPreview(text, toPhone)
            problem = null
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(when (current?.toPhone) {
            null -> "剪贴板"
            false -> "粘贴到 Linux？"
            true -> "复制到手机？"
        }) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (current == null) {
                    Hint("只在你选择方向后读取文本。确认预览后才传送，两个剪贴板不会自动同步。")
                    Button({
                        val text = runCatching { clipboard.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
                        inspect(text, false)
                    }, enabled = !waiting, modifier = Modifier.fillMaxWidth()) { Text("手机 → Linux 输入") }
                    OutlinedButton({
                        waiting = true
                        scope.launch {
                            inspect(host.readDesktopClipboard(), true)
                            waiting = false
                        }
                    }, enabled = !waiting, modifier = Modifier.fillMaxWidth()) {
                        Text(if (waiting) "正在读取…" else "Linux → 手机剪贴板")
                    }
                } else {
                    if (!current.toPhone) {
                        Text("内容会输入当前窗口，换行可能执行命令。请先检查全文。", color = Warm, fontSize = 14.sp)
                    }
                    Text(current.text, fontFamily = FontFamily.Monospace, color = TextMain, fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(10.dp)).padding(12.dp))
                }
                problem?.let { Text(it, color = Warm) }
            }
        },
        dismissButton = { TextButton(close) { Text("取消") } },
        confirmButton = {
            if (current != null) TextButton({
                if (host.state.value.runId != run || !host.state.value.workstation) {
                    close()
                } else if (current.toPhone) {
                    runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Linux", current.text)) }
                        .onSuccess { close() }.onFailure { problem = "写入剪贴板失败" }
                } else if (host.sendDesktopText(current.text, false)) close()
                else problem = "输入失败，请重试"
            }) { Text(if (current.toPhone) "复制" else "粘贴到当前窗口") }
        }
    )
}
