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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.cordihost.host.HostController
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

private data class App(val id: String, val name: String, val glyph: Glyph, val tint: Color)
private val blue = Color(0xFF9CCAFF)
private val lilac = Color(0xFFCAADFB)
private val apps = listOf(
    App("files", "文件", Glyph.Folder, Warm),
    App("editor", "文本编辑", Glyph.Edit, blue),
    App("images", "图片", Glyph.Image, lilac),
    App("terminal", "终端", Glyph.Terminal, Mint),
    App("software", "软件中心", Glyph.Software, Alert),
    App("share", "共享目录", Glyph.Link, Mint),
    App("archive", "压缩包", Glyph.Archive, Warm),
    App("calculator", "计算器", Glyph.Calculator, blue),
    App("tasks", "任务管理", Glyph.Cpu, Alert),
    App("apps", "全部应用", Glyph.Apps, lilac)
)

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
                    LaunchedEffect(host) {
                        while (isActive) {
                            host.requestWindows()
                            delay(1100)
                        }
                    }
                    if (clients.isEmpty()) Hint("暂无窗口，可从「桌面应用」打开程序。")
                    for (item in clients) {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(if (item.active) Color(0xFF25463F) else Ink)
                                .clickable { host.focusWindow(item.id); close() }.padding(13.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(item.title, color = TextMain, fontSize = 15.sp,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(item.program, color = if (item.active) Mint else Muted, fontSize = 12.sp)
                            }
                            if (item.active) Mark(Glyph.Check, tint = Mint)
                        }
                    }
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
