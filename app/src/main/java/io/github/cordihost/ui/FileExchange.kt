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
import io.github.cordihost.host.DocumentExchange
import io.github.cordihost.terminal.SharedFile

@Composable
internal fun FileAction(exchange: DocumentExchange, run: Long) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val data by exchange.state.collectAsStateWithLifecycle()
    var open by rememberSaveable(run) { mutableStateOf(false) }
    var pickerRun by rememberSaveable { mutableLongStateOf(-1L) }
    var exportName by rememberSaveable { mutableStateOf("") }
    var exportSize by rememberSaveable { mutableLongStateOf(0) }

    val source = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && run == pickerRun) exchange.importDocument(run, uri)
        pickerRun = -1L
    }
    val destination = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && run == pickerRun && exportName.isNotEmpty()) {
            exchange.exportDocument(run, SharedFile(exportName, exportSize), uri)
        }
        exportName = ""
        pickerRun = -1L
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
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("文件交换") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Mark(Glyph.Folder, tint = Mint)
                    Text("~/Share", Modifier.weight(1f).padding(start = 9.dp),
                        color = TextMain, fontFamily = FontFamily.Monospace)
                    if (idle) IconAction(Glyph.Refresh, "刷新文件", { exchange.refresh(run) })
                }
                Text("导入文件会保留原名。将要导出的文件放在此目录，再点选下方文件保存到手机。",
                    color = Muted, fontSize = 14.sp, lineHeight = 21.sp)
                Button(
                    onClick = { launchPicker { source.launch(arrayOf("*/*")) } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    enabled = idle, shape = RoundedCornerShape(13.dp)
                ) {
                    Text("从手机导入")
                }
                data.working?.let { title ->
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("$title · ${Formatter.formatShortFileSize(context, data.bytes)}", color = Mint)
                }
                data.message?.let { Text(it, color = if (data.failed) Alert else Mint, fontSize = 14.sp) }
                HorizontalDivider(color = Line)
                Text("最近 32 个文件 · 每个最多 32 MiB", color = Muted, fontSize = 13.sp)
                if (idle && data.items.isEmpty() && !data.failed) {
                    Text("目录中还没有可导出的文件", color = Muted, fontSize = 14.sp)
                }
                for (file in data.items) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ink)
                            .clickable(enabled = idle, onClickLabel = "保存到手机") {
                                exportName = file.name
                                exportSize = file.bytes
                                launchPicker { destination.launch(file.name) }
                            }.padding(12.dp), verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(file.name, maxLines = 2, color = TextMain, overflow = TextOverflow.Ellipsis)
                            Text(Formatter.formatShortFileSize(context, file.bytes), fontSize = 12.sp, color = Muted)
                        }
                        Mark(Glyph.Download, Modifier.padding(start = 10.dp), tint = Mint)
                    }
                }
            }
        },
        confirmButton = { TextButton({ open = false }) { Text("关闭") } },
        dismissButton = {
            if (!idle) TextButton({ exchange.cancel() }) { Text("取消传输", color = Alert) }
        }
    )
}
