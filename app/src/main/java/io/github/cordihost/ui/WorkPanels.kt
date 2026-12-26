package io.github.cordihost.ui

import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.*
import io.github.cordihost.terminal.ConsoleView
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun TerminalPanel(
    state: HostState, host: HostController, back: () -> Unit, showDesktop: () -> Unit,
    stop: () -> Unit, showAgent: () -> Unit
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val keyboard = LocalSoftwareKeyboardController.current
    var console by remember { mutableStateOf<ConsoleView?>(null) }
    var paste by remember { mutableStateOf<String?>(null) }
    val active = state.phase == Phase.ACTIVE
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Glyph.Back, "返回工作区", { keyboard?.hide(); back() })
            Box(Modifier.weight(1f)) {
                Indicator(
                    if (state.backend == Backend.AVF) "Debian 13" else "本机终端",
                    if (active) Mint else Muted
                )
            }
            if (active && host.activeFiles != null) FileAction(host.exchange, state.runId, host.activeFiles?.modern == true)
            if (state.activeGuest) IconAction(Glyph.Desktop, "图形桌面", { keyboard?.hide(); showDesktop() })
            if (active) IconAction(Glyph.Keyboard, "显示键盘", { console?.keyboard() })
            if (state.busy && (state.phase != Phase.STOPPING || state.ableToForceStop)) {
                IconAction(Glyph.Stop, "停止会话", stop, tint = Alert)
            }
        }
        HorizontalDivider(color = Line)
        if (state.fallback != null) {
            Text("AVF 启动失败，已切换到本机终端。点此返回工作区查看。", fontSize = 13.sp, color = Warm,
                modifier = Modifier.fillMaxWidth().clickable(onClick = back).padding(12.dp))
        }
        AndroidView(
            factory = { ConsoleView(it, host).also { view -> console = view } },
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
                IconAction(Glyph.Paste, "粘贴", {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                    if (text.isNullOrEmpty() || text.length > 65536) {
                        Toast.makeText(context, "剪贴板没有可用的短文本", Toast.LENGTH_SHORT).show()
                    } else if (text.any { it.code < 32 || it.code == 127 }) paste = text
                    else host.keys(text)
                }, tint = Mint)
                for ((label, data) in listOf(
                    "Esc" to "\u001b", "Tab" to "\t", "^C" to "\u0003", "↑" to "\u001b[A", "↓" to "\u001b[B",
                    "←" to "\u001b[D", "→" to "\u001b[C", "^D" to "\u0004", "^L" to "\u000c", "^Z" to "\u001a",
                    "^A" to "\u0001", "^E" to "\u0005", "^R" to "\u0012", "^X" to "\u0018", "^O" to "\u000f",
                    "Home" to "\u001b[H", "End" to "\u001b[F"
                )) QuickKey(label) { host.keys(data) }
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
    paste?.let { value ->
        AlertDialog(
            onDismissRequest = { paste = null },
            title = { Text("粘贴到终端？") },
            text = { Text("文本含换行或控制字符，可能直接执行命令。\n\n${value.take(350)}") },
            confirmButton = { TextButton({ host.keys(value); paste = null }) { Text("确认粘贴") } },
            dismissButton = { TextButton({ paste = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun QuickKey(text: String, tap: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFF252E32))
            .clickable(onClick = tap).heightIn(min = 46.dp).widthIn(min = 45.dp).padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) { Text(text, fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = TextMain) }
}

@Composable
internal fun DesktopPanel(state: HostState, host: HostController, back: () -> Unit) {
    val frame by host.desktop.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var input by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf("") }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var force = true
            while (true) {
                host.requestFrame(force)
                force = false
                delay(170)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Glyph.Back, "返回终端", back)
            Box(Modifier.weight(1f)) { Indicator("Debian 桌面", Mint) }
            IconAction(Glyph.Expand, "适应屏幕", { zoom = 1f; pan = Offset.Zero })
            IconAction(Glyph.Keyboard, "桌面输入", { input = !input })
        }
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
            val bitmap = frame
            if (bitmap == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state.desktopError == null) CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 3.dp)
                    Text(state.desktopError ?: "正在启动 X11 桌面…", Modifier.padding(16.dp), color = Muted)
                }
            } else {
                Box(
                    Modifier.fillMaxSize().pointerInput(host) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val scale = minOf(size.width / 1024f, size.height / 640f)
                            val center = Offset(size.width / 2f, size.height / 2f)
                            fun point(pos: Offset): Offset =
                                (pos - center - pan) / (scale * zoom) + Offset(512f, 320f)
                            fun send(verb: String, pos: Offset, button: Int = 1) {
                                val p = point(pos)
                                val x = p.x.roundToInt().coerceIn(0, 1023)
                                val y = p.y.roundToInt().coerceIn(0, 639)
                                host.desktopInput("$verb $x $y $button")
                            }
                            var multiple = false
                            var drag = false
                            var last = down.position
                            val first = point(last)
                            val inside = first.x in 0f..1023f && first.y in 0f..639f
                            do {
                                val event = awaitPointerEvent()
                                if (event.changes.size > 1) {
                                    if (drag) { send("up", last); drag = false }
                                    multiple = true
                                    val factor = event.calculateZoom()
                                    val centroid = event.calculateCentroid(useCurrent = false)
                                    if (factor.isFinite() && centroid.x.isFinite() && centroid.y.isFinite()) {
                                        val next = (zoom * factor).coerceIn(1f, 4f)
                                        val moved = pan + event.calculatePan() +
                                            (centroid - center - pan) * (1 - next / zoom)
                                        val limitX = maxOf(0f, 512 * scale * next - center.x)
                                        val limitY = maxOf(0f, 320 * scale * next - center.y)
                                        pan = Offset(moved.x.coerceIn(-limitX, limitX), moved.y.coerceIn(-limitY, limitY))
                                        zoom = next
                                    }
                                } else if (!multiple && inside) {
                                    val touch = event.changes.first()
                                    last = touch.position
                                    if (touch.pressed) {
                                        if (!drag && (last - down.position).getDistance() > viewConfiguration.touchSlop) {
                                            drag = true
                                            send("down", down.position)
                                        }
                                        if (drag) send("move", last)
                                    } else if (drag) {
                                        send("up", last)
                                    } else {
                                        val held = touch.uptimeMillis - down.uptimeMillis
                                        send("click", last, if (held >= viewConfiguration.longPressTimeoutMillis) 3 else 1)
                                    }
                                }
                                event.changes.forEach { it.consume() }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                ) {
                    Image(
                        bitmap.asImageBitmap(), contentDescription = "Linux 桌面",
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = zoom; scaleY = zoom
                            translationX = pan.x; translationY = pan.y
                        }
                    )
                }
            }
        }
        if (input) {
            Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                val send = {
                    for (c in typing) host.desktopInput("key " + if (c == ' ') "space" else c.toString())
                    typing = ""
                }
                OutlinedTextField(
                    value = typing, onValueChange = { text ->
                        if (text.length <= 128 && text.all { it.code in 32..126 }) typing = text
                    }, placeholder = { Text("英文输入") }, singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() })
                )
                TextButton({ send() }) { Text("发送") }
                QuickKey("⌫") { host.desktopInput("key BackSpace") }
                Spacer(Modifier.width(4.dp))
                QuickKey("↵") { send(); host.desktopInput("key Return") }
            }
        } else {
            Text("轻触点击  ·  长按右键  ·  双指缩放和平移",
                Modifier.align(Alignment.CenterHorizontally).padding(10.dp), color = Muted, fontSize = 12.sp)
        }
    }
}
