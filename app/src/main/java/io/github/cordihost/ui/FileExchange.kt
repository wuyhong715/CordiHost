package io.github.cordihost.ui

import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.cordihost.host.DesktopViewer
import io.github.cordihost.host.DocumentExchange
import io.github.cordihost.host.FileActionKind
import io.github.cordihost.terminal.SharedFile

@Composable
internal fun FileAction(
    exchange: DocumentExchange, run: Long, modern: Boolean,
    viewShare: (() -> Unit)? = null, viewDocument: ((String, SharedFile) -> Unit)? = null
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val data by exchange.state.collectAsStateWithLifecycle()
    var open by rememberSaveable(run) { mutableStateOf(false) }
    var pickerRun by rememberSaveable { mutableLongStateOf(-1L) }
    var exportName by rememberSaveable { mutableStateOf("") }
    var exportSize by rememberSaveable { mutableLongStateOf(0) }
    var exportFolder by rememberSaveable { mutableStateOf("") }
    var selected by remember(run, data.folder) { mutableStateOf<SharedFile?>(null) }

    val source = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && run == pickerRun) exchange.importDocuments(run, uris)
        pickerRun = -1L
    }
    val destination = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && run == pickerRun && exportName.isNotEmpty()) {
            exchange.exportDocument(run, SharedFile(exportName, exportSize), exportFolder, uri)
        }
        exportName = ""
        pickerRun = -1L
    }
    LaunchedEffect(data.show) {
        if (data.show) {
            keyboard?.hide()
            selected = null
            open = true
            exchange.shown()
        }
    }
    fun launchPicker(action: () -> Unit) {
        pickerRun = run
        runCatching(action).onFailure {
            pickerRun = -1L
            Toast.makeText(context, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
        }
    }
    IconAction(Glyph.Folder, "文件交换", {
        keyboard?.hide()
        open = true
        exchange.refresh(run)
    })
    if (!open) return
    val idle = data.working == null
    val chosen = selected
    if (chosen != null && idle && chosen in data.items) {
        FileOptionsDialog(chosen, data.folder, { selected = null },
            if (viewDocument == null) null else ({
                selected = null
                open = false
                viewDocument(data.folder, chosen)
            })) { action ->
            selected = null
            if (!exchange.offerCopy(run, chosen, data.folder, action)) {
                Toast.makeText(context, "请刷新文件列表后再试", Toast.LENGTH_SHORT).show()
            }
        }
        return
    }
    fun dismiss() {
        if (exchange.state.value.offering) exchange.cancel()
        selected = null
        open = false
    }
    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text("文件交换") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Mark(Glyph.Folder, tint = Mint)
                    Text("~/Share" + if (data.folder.isEmpty()) "" else "/" + data.folder,
                        Modifier.weight(1f).padding(start = 9.dp), maxLines = 3, overflow = TextOverflow.Ellipsis,
                        color = TextMain, fontFamily = FontFamily.Monospace)
                    if (idle) IconAction(Glyph.Refresh, "刷新文件", { exchange.refresh(run) })
                }
                Text("点文件保存到手机，点右侧更多可打开文件或分享副本。支持多选导入。",
                    color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                Button(
                    onClick = { launchPicker { source.launch(arrayOf("*/*")) } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    enabled = idle, shape = RoundedCornerShape(13.dp)
                ) {
                    Text("从手机导入")
                }
                if (viewShare != null) {
                    OutlinedButton({
                        dismiss()
                        viewShare()
                    }, modifier = Modifier.fillMaxWidth(), enabled = idle, shape = RoundedCornerShape(13.dp)) {
                        Mark(Glyph.Desktop, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("在桌面查看共享目录")
                    }
                }
                data.working?.let { title ->
                    val size = data.total ?: 0
                    if (size > 0) LinearProgressIndicator(progress = { (data.bytes.toFloat() / size).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("$title · ${Formatter.formatShortFileSize(context, data.bytes)}" +
                        if (size > 0) " / " + Formatter.formatShortFileSize(context, size) else "", color = Mint)
                }
                data.message?.let { Text(it, color = if (data.failed) Alert else Mint, fontSize = 14.sp) }
                HorizontalDivider(color = Line)
                if (modern) {
                    if (data.folder.isNotEmpty()) TextButton({
                        exchange.refresh(run, data.folder.substringBeforeLast('/', ""))
                    }, enabled = idle) { Text("返回上一级") }
                    if (data.cursor.isNotEmpty()) TextButton({ exchange.refresh(run) }, enabled = idle) { Text("回到第一页") }
                } else Text("旧版来宾 · 最近 32 个文件 · 每个最多 32 MiB", color = Muted, fontSize = 13.sp)
                if (idle && data.items.isEmpty() && !data.failed) {
                    Text("目录中还没有可导出的文件", color = Muted, fontSize = 14.sp)
                }
                for (file in data.items) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ink)
                            .clickable(enabled = idle, onClickLabel = if (file.directory) "打开目录" else "保存到手机") {
                                if (file.directory) {
                                    val folder = runCatching { SharedFile.join(data.folder, file.name) }.getOrNull()
                                    if (folder != null) exchange.refresh(run, folder)
                                    else Toast.makeText(context, "路径过长或目录层级过深", Toast.LENGTH_SHORT).show()
                                    return@clickable
                                }
                                exportName = file.name
                                exportSize = file.bytes
                                exportFolder = data.folder
                                launchPicker { destination.launch(file.name) }
                            }.padding(start = 12.dp, end = 5.dp, top = 6.dp, bottom = 6.dp)
                            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(file.name, maxLines = 2, color = TextMain, overflow = TextOverflow.Ellipsis)
                            Text(if (file.directory) "文件夹" else Formatter.formatShortFileSize(context, file.bytes),
                                fontSize = 12.sp, color = Muted)
                        }
                        Mark(if (file.directory) Glyph.Folder else Glyph.Download, Modifier.padding(horizontal = 9.dp), tint = Mint)
                        if (!file.directory && idle) IconAction(Glyph.More, "更多操作 · ${file.name}", { selected = file })
                    }
                }
                if (data.items.size == SharedFile.PAGE) TextButton({
                    exchange.refresh(run, data.folder, data.items.last().name)
                }, enabled = idle) { Text("下一页") }
            }
        },
        confirmButton = { TextButton(::dismiss) { Text("关闭") } },
        dismissButton = {
            if (!idle) TextButton({ exchange.cancel() }) { Text("取消传输", color = Alert) }
        }
    )
}

@Composable
private fun FileOptionsDialog(
    file: SharedFile, folder: String, dismiss: () -> Unit, openDesktop: (() -> Unit)?,
    choose: (FileActionKind) -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss, title = { Text("文件操作") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("~/Share/" + (if (folder.isEmpty()) "" else "$folder/") + file.name,
                    color = TextMain, fontFamily = FontFamily.Monospace)
                val viewer = DesktopViewer.forFile(file)
                if (openDesktop != null && viewer != null) {
                    Button(openDesktop, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(viewer.label) }
                    Hint(if (viewer == DesktopViewer.EDITOR) "保存会改动 Linux 共享目录中的文件。" else "在 Linux 桌面查看原图。")
                    HorizontalDivider(color = Line)
                }
                Hint("交给手机应用时会创建 " + Formatter.formatShortFileSize(LocalContext.current, file.bytes) +
                    " 的缓存副本。所选应用只能临时读取副本。")
                OutlinedButton({ choose(FileActionKind.OPEN) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Mark(Glyph.External, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("用手机应用打开")
                }
                OutlinedButton({ choose(FileActionKind.SHARE) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("分享副本")
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text("取消") } }
    )
}
