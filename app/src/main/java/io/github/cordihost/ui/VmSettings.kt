package io.github.cordihost.ui

import android.content.Intent
import android.os.StatFs
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.*
import io.github.cordihost.terminal.NetworkUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

@Composable
internal fun VmResources(
    state: HostState, memory: (Int) -> Unit, disk: (Int) -> Unit, cpu: (Int) -> Unit,
    mode: (NetworkMode) -> Unit, wipe: () -> Unit, usage: () -> NetworkUsage?,
    avfMode: (Preference) -> Unit,
    softwareVirtioGpu: (Boolean) -> Unit = {}, avfGfxstream: (Boolean) -> Unit = {}
) {
    val editable = !state.busy && !state.deleting
    val context = LocalContext.current
    val available by produceState<Long?>(null, context, state.phase, state.deleting, state.volumeGiB) {
        value = withContext(Dispatchers.IO) {
            runCatching { StatFs(context.filesDir.path).availableBytes }.getOrNull()
        }
    }
    Section(when {
        state.software -> "Debian · 软件模拟"
        state.preference == Preference.PROTECTED -> "Debian · 受保护 AVF（实验）"
        else -> "Debian · 自托管 AVF"
    }) {
        if (!state.software) {
            Choice(
                listOf(Preference.AUTO, Preference.AVF, Preference.PROTECTED),
                state.preference,
                {
                    when (it) {
                        Preference.AUTO -> "自动"
                        Preference.AVF -> "标准 AVF"
                        Preference.PROTECTED -> "受保护 AVF（实验）"
                        else -> "AVF"
                    }
                },
                avfMode,
                enabled = editable,
                modifier = Modifier.background(Ink, RoundedCornerShape(16.dp))
            )
            Hint(when (state.preference) {
                Preference.AUTO -> "自动优先使用非保护 AVF。仅支持 protected VM 的设备请在这里选择实验模式。"
                Preference.AVF -> "使用非保护 AVF。设备仅支持 protected VM 时，启动会被系统拒绝。"
                Preference.PROTECTED -> "使用 protected AVF。设备需支持 protected VM，Guest 内核和设备策略仍由系统校验。"
                else -> ""
            })
        }
        val maximum = state.deviceMemoryMiB.coerceAtLeast(1536)
        ResourceMenu("内存", state.memory, RuntimePolicy.memoryChoices.filter { it <= maximum },
            editable, { if (it == 1536) "1.5 GiB" else (it / 1024).toString() + " GiB" }, memory)
        if (state.memory > maximum * 2 / 3) {
            Text("手机物理内存约 " + maximum + " MiB。请为 Android 保留空间，以减少系统回收。",
                color = Warm, fontSize = 13.sp)
        }
        val cpuName = { value: Int ->
            when (value) {
                RuntimePolicy.MATCH_HOST -> "匹配宿主"
                1 -> "单核"
                else -> "$value 核"
            }
        }
        if (state.software) {
            ResourceMenu("模拟 CPU", state.processorCount, (1..state.softwareCpuLimit).toList(),
                editable, cpuName, cpu)
            Hint("增加模拟核心会消耗更多电量。软件模式和 AVF 各自保留独立的系统盘。")
            Choice(listOf(false, true), state.softwareVirtioGpu,
                { if (it) "virtio-gpu（实验）" else "兼容显示" }, softwareVirtioGpu,
                enabled = editable, modifier = Modifier.background(Ink, RoundedCornerShape(16.dp)))
            Hint(if (state.softwareVirtioGpu)
                "下次启动会向 QEMU 添加 virtio-gpu-pci，并在 Debian 中暴露 DRM card/render 节点。部分 Termux QEMU 版本会与专用显示通道冲突，启动失败时请切回兼容显示。"
                else "兼容显示使用独立 virtio-serial 通道。启用 virtio-gpu 后需要重新启动来宾才会生效。")
        } else if (state.fixedCpuLimit > 1) {
            ResourceMenu("CPU 拓扑", state.processorCount, (RuntimePolicy.MATCH_HOST..state.fixedCpuLimit).toList(),
                editable, cpuName, cpu)
        } else {
            Text("CPU 拓扑", color = TextMain, fontWeight = FontWeight.Medium)
            Choice(listOf(RuntimePolicy.MATCH_HOST, 1), state.processorCount, cpuName, cpu, enabled = editable,
                modifier = Modifier.background(Ink, RoundedCornerShape(16.dp)))
        }
        if (!state.software) {
            Choice(listOf(false, true), state.avfGfxstream && state.preference != Preference.PROTECTED,
                { if (it) "gfxstream + 宿主 Surface（实验）" else "AVF 兼容显示" }, avfGfxstream,
                enabled = editable && state.preference != Preference.PROTECTED,
                modifier = Modifier.background(Ink, RoundedCornerShape(16.dp)))
            Hint(if (state.preference == Preference.PROTECTED)
                "受保护 AVF 实验模式固定使用兼容控制台，不会尝试 gfxstream 宿主 Surface。"
                else if (state.avfGfxstream)
                "使用 Android 原生 AVF gfxstream、Vulkan 和宿主显示服务。需要系统提供对应 API，失败时请关闭此开关回到兼容 AVF 启动。"
                else "使用 vm.json 兼容 AVF 显示路径。gfxstream 只在支持相关 Android API 的设备上可用。")
        }
        HorizontalDivider(color = Line)
        ResourceMenu("系统磁盘", state.volumeGiB,
            RuntimePolicy.diskChoices.filter { it >= (state.installedGiB ?: 0) },
            editable, { if (it == 1024) "1 TiB" else "$it GiB" }, disk)
        val installed = state.installedGiB
        if (installed != null && installed > 0 && installed < state.volumeGiB) {
            Text("将在下次启动时从 " + installed + " GiB 扩容。此操作无法缩小磁盘，请先备份重要文件。",
                color = Warm, fontSize = 13.sp)
        }
        available?.let { free ->
            val low = free < 3L * RuntimePolicy.GIB
            Text("手机可用空间 · " + Formatter.formatShortFileSize(context, free) +
                if (low) "，建议至少留出 3 GiB" else "",
                color = if (low) Warm else Muted, fontSize = 14.sp)
            if (!low && state.volumeGiB * RuntimePolicy.GIB > free) {
                Hint("虚拟容量超过手机剩余空间。请留意实际占用量，空间用尽时来宾写入会失败。")
            }
        }
        Hint("磁盘按写入量占用手机空间，只能扩容。" + if (state.software)
            "此盘存放在应用私有空间。卸载或清除应用数据会删除磁盘，请提前备份。"
            else "系统可能清理 /data/local/tmp 中的磁盘，卸载前请导出数据并删除磁盘。")
        if (state.disk == true) {
            TextButton(wipe, enabled = editable && (state.software || state.probe.capability != Capability.CHECKING)) {
                Mark(Glyph.Trash, tint = if (editable) Alert else Muted)
                Spacer(Modifier.width(6.dp))
                Text(if (state.deleting) "正在删除" else "删除虚拟磁盘", color = if (editable) Alert else Muted)
            }
        } else Text(if (state.disk == false) "尚未创建磁盘" else if (state.software) "等待检查磁盘" else "授权后检查磁盘", color = Muted)
    }
    Section("Debian 网络") {
        Choice(NetworkMode.entries, state.networkMode, {
            when (it) {
                NetworkMode.OFFLINE -> "离线"
                NetworkMode.HTTPS -> "仅 HTTPS"
                NetworkMode.INTERNET -> "公网"
            }
        }, mode, enabled = editable)
        Hint(when (state.networkMode) {
            NetworkMode.OFFLINE -> "不提供外网连接。仍可从手机访问主动映射的来宾服务。"
            NetworkMode.HTTPS -> "只通过代理访问公网域名的 443 端口，适用于 APT 和支持 HTTPS_PROXY 的软件。"
            NetworkMode.INTERNET -> "使用手机网络流量，支持公网 TCP、UDP 和系统 DNS。普通程序可直接联网。默认不开放任何入站端口。"
        })
        if (state.activeGuest && state.networkMode != NetworkMode.OFFLINE) {
            val fallback = state.networkMode == NetworkMode.INTERNET && !state.publicNetwork
            Indicator(when {
                !state.online -> "等待网络就绪"
                fallback -> "当前来宾仅提供 HTTPS 代理"
                state.publicNetwork -> "公网接口已启动"
                else -> "HTTPS 代理已启动"
            }, if (state.online && !fallback) Mint else Warm)
            if (state.online) TrafficSummary(state.runId, usage)
        }
    }
}

@Composable
private fun TrafficSummary(run: Long, usage: () -> NetworkUsage?) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentUsage by rememberUpdatedState(usage)
    val snapshot by produceState<NetworkUsage?>(null, run, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                value = currentUsage()
                delay(1000)
            }
        }
    }
    snapshot?.let { totals ->
        val received = Formatter.formatShortFileSize(context, totals.received)
        val sent = Formatter.formatShortFileSize(context, totals.sent)
        Text("本次公网收发量", color = TextMain, fontWeight = FontWeight.Medium)
        Text("接收 $received  ·  发送 $sent  ·  DNS ${totals.dnsQueries} 次", color = Mint, fontSize = 14.sp)
        Hint("只统计转发的公网数据，不含本机预览、系统 DNS 流量和网络协议开销。")
    }
}

@Composable
private fun ResourceMenu(
    label: String, selected: Int, values: List<Int>, enabled: Boolean,
    format: (Int) -> String, onSelect: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                .clickable(enabled = enabled) { expanded = true },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, Modifier.weight(1f), color = TextMain, fontWeight = FontWeight.Medium)
            Text(format(selected), color = if (enabled) Mint else Muted)
            Mark(Glyph.Next, Modifier.padding(start = 5.dp).size(16.dp), Muted)
        }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            for (item in values) {
                DropdownMenuItem(
                    text = { Text(format(item)) },
                    trailingIcon = { if (item == selected) Mark(Glyph.Check, tint = Mint) },
                    onClick = { onSelect(item); expanded = false }
                )
            }
        }
    }
}

@Composable
internal fun PreviewSection(
    state: HostState, addPort: (Int, Int) -> Unit, removePort: (Int) -> Unit,
    openWeb: (PreviewPort) -> Unit = {}
) {
    val context = LocalContext.current
    var guest by rememberSaveable(state.runId) { mutableStateOf("8000") }
    var phone by rememberSaveable(state.runId) { mutableStateOf("") }
    val remote = guest.toIntOrNull() ?: 0
    val local = if (phone.isEmpty()) remote else phone.toIntOrNull() ?: 0
    Section("本地 Web UI") {
        Hint("端口只监听手机回环地址。全屏 WebView 由 Android 合成，绕过 Debian X11 桌面渲染并使用手机图形管线。")
        if (!state.previewAvailable) {
            Hint(if (state.activeGuest) "当前来宾镜像不支持端口映射。" else "启动 Debian 后可在这里映射本地服务。")
            return@Section
        }
        for (rule in state.previews) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(rule.url, color = Mint, fontSize = 14.sp)
                    Text("Debian · " + rule.guest, color = Muted, fontSize = 12.sp)
                }
                IconAction(Glyph.External, "在浏览器打开端口 " + rule.phone, {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, rule.url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
                    }.onFailure { Toast.makeText(context, "请在浏览器中打开该地址", Toast.LENGTH_SHORT).show() }
                })
                IconAction(Glyph.Maximize, "全屏打开端口 " + rule.phone, { openWeb(rule) }, tint = Mint)
                IconAction(Glyph.Stop, "关闭映射 " + rule.phone, { removePort(rule.phone) }, tint = Alert)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PortField(guest, "来宾端口", "", Modifier.weight(1f)) { guest = it }
            PortField(phone, "手机端口", "默认相同", Modifier.weight(1f)) { phone = it }
        }
        if (phone.isEmpty() && remote in 1..1023) Hint("请指定 1024 至 65535 的手机端口。")
        state.previewError?.let { Text(it, color = Alert, fontSize = 14.sp) }
        Button({ addPort(local, remote) }, enabled = remote in 1..65535 && local in 1024..65535,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp)) {
            Text("添加映射")
        }
    }
}

@Composable
private fun PortField(value: String, label: String, hint: String, modifier: Modifier, change: (String) -> Unit) {
    OutlinedTextField(value, { v -> if (v.length <= 5 && v.all { it in '0'..'9' }) change(v) },
        modifier = modifier, singleLine = true, label = { Text(label, fontSize = 13.sp) },
        placeholder = { Text(hint, fontSize = 13.sp) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}
