package io.github.cordihost.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.HostController
import io.github.cordihost.host.WindowAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private data class App(val id: String, val name: String, val glyph: Glyph, val tint: Color, val program: String)
private val blue = Color(0xFF9CCAFF)
private val lilac = Color(0xFFCAADFB)
private val apps = listOf(
    App("files", "文件", Glyph.Folder, Warm, "thunar"),
    App("editor", "文本编辑", Glyph.Edit, blue, "mousepad"),
    App("images", "图片", Glyph.Image, lilac, "ristretto"),
    App("terminal", "终端", Glyph.Terminal, Mint, "xterm"),
    App("software", "软件中心", Glyph.Software, Alert, "cordisoftware"),
    App("share", "共享目录", Glyph.Link, Mint, "thunar"),
    App("archive", "压缩包", Glyph.Archive, Warm, "xarchiver"),
    App("calculator", "计算器", Glyph.Calculator, blue, "galculator"),
    App("tasks", "任务管理", Glyph.Cpu, Alert, "taskmanager"),
    App("apps", "全部应用", Glyph.Apps, lilac, "appfinder")
)

/** A cold GTK launch under software emulation can take a long time. Report
 * the request until the window is active. Never launch a second copy on timeout. */
@Composable
internal fun LaunchIndicator(id: String, host: HostController, modifier: Modifier, done: () -> Unit) {
    val app = apps.firstOrNull { it.id == id }
    if (app == null && id != "desktop") return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val software = host.state.value.software
    var slow by remember(id) { mutableStateOf(false) }
    var timeout by remember(id) { mutableStateOf(false) }
    LaunchedEffect(lifecycle, id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            repeat(if (software) 100 else 90) {
                host.requestWindows()
                delay(when {
                    it < 6 -> 650L
                    software && it >= 14 -> 3500L
                    else -> 1800L
                })
                if (it >= 10 && software) slow = true
                if (host.windows.value.any { window ->
                        app == null || (window.active && window.program.contains(app.program, ignoreCase = true))
                    }) {
                    done()
                    return@repeatOnLifecycle
                }
            }
            timeout = true
            delay(6000)
            done()
        }
    }
    Row(modifier.padding(10.dp).clip(RoundedCornerShape(14.dp)).background(Surface)
        .semantics { liveRegion = LiveRegionMode.Polite }.clickable(onClickLabel = "隐藏提示", onClick = done)
        .padding(horizontal = 15.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!timeout) CircularProgressIndicator(Modifier.size(17.dp), color = app?.tint ?: Mint, strokeWidth = 2.dp)
        val message = when {
            timeout -> "仍在等待窗口，可点「切换窗口」查看"
            app == null -> "正在准备桌面窗口…"
            else -> "正在打开${app.name}…"
        }
        Column {
            Text(message, color = if (timeout) Warm else TextMain, fontSize = 14.sp)
            if (!timeout && slow) {
                Text("软件模拟启动较慢，轻点可隐藏提示", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun AppDock(launch: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (app in apps.take(5)) {
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).clickable { launch(app.id) }
                    .padding(vertical = 7.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(40.dp).background(app.tint.copy(alpha = .12f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center) { Mark(app.glyph, Modifier.size(22.dp), app.tint) }
                Text(app.name, fontSize = 12.sp, color = TextMain, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun DesktopChooser(
    windows: Boolean, host: HostController, close: () -> Unit, launch: (String) -> Unit
) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (windows) "切换窗口" else "桌面应用") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (windows) {
                    val clients by host.windows.collectAsStateWithLifecycle()
                    val controls = "windows-v2" in host.state.value.guestCapabilities
                    LaunchedEffect(host) {
                        while (isActive) {
                            host.requestWindows()
                            delay(1100)
                        }
                    }
                    if (clients.isEmpty()) Hint("暂无窗口，可从「桌面应用」打开程序。")
                    for (item in clients) {
                        fun manageWindow(action: WindowAction) {
                            host.windowAction(item.id, action)
                            close()
                        }
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(if (item.active) Color(0xFF25463F) else Ink)
                                .clickable { manageWindow(WindowAction.FOCUS) }
                                .padding(start = 13.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(item.title, color = TextMain, fontSize = 15.sp,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(item.program, color = if (item.active) Mint else Muted,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                            }
                            when {
                                item.minimized -> Text("已最小化", color = Muted, fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp))
                                controls -> {
                                    IconAction(Glyph.Minimize, "最小化 · ${item.title}", { manageWindow(WindowAction.MINIMIZE) })
                                    if (item.maximized) IconAction(Glyph.Restore, "还原 · ${item.title}",
                                        { manageWindow(WindowAction.RESTORE) }, tint = Mint)
                                    else IconAction(Glyph.Enlarge, "最大化 · ${item.title}",
                                        { manageWindow(WindowAction.MAXIMIZE) }, tint = Mint)
                                }
                                item.active -> Mark(Glyph.Check, tint = Mint)
                            }
                        }
                    }
                    if (controls && clients.isNotEmpty()) Hint("点名称切换窗口，右侧按钮可最小化、最大化或还原。")
                } else {
                    for (pair in apps.chunked(2)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (app in pair) {
                                Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                    .background(app.tint.copy(alpha = .09f))
                                    .clickable { close(); launch(app.id) }.heightIn(min = 55.dp)
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Mark(app.glyph, Modifier.size(20.dp), app.tint)
                                    Spacer(Modifier.width(8.dp))
                                    Text(app.name, fontSize = 14.sp, color = TextMain)
                                }
                            }
                        }
                    }
                    Hint("「共享目录」打开 ~/Share，可用工具栏的文件交换与手机互传。")
                }
            }
        },
        confirmButton = { TextButton(close) { Text("关闭") } }
    )
}
