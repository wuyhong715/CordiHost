package io.github.cordihost.ui

import android.os.Process
import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.HostController
import io.github.cordihost.host.HostState
import io.github.cordihost.host.SessionStats
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private data class Readout(
    val stats: SessionStats,
    val rss: Long? = null,
    val cpu: Long? = null,
    val download: Long? = null,
    val upload: Long? = null
)

@Composable
internal fun GraphicsControls(host: HostController, state: HostState) {
    val graphics by host.performance.graphics.collectAsStateWithLifecycle()
    val label = when {
        !state.preferGles -> "兼容绘制 · Android Canvas"
        graphics.fallback && state.activeGuest -> "OpenGL ES 不可用，已切换至 Canvas"
        graphics.active && graphics.software -> "OpenGL ES · 软件渲染"
        graphics.active -> "OpenGL ES · 已启用"
        else -> "打开桌面时检测 OpenGL ES"
    }
    Indicator(label, when {
        !state.preferGles || !state.activeGuest -> Muted
        graphics.fallback || graphics.software -> Warm
        graphics.active -> Mint
        else -> Muted
    })
    Choice(listOf(true, false), state.preferGles, { if (it) "GPU 优先" else "兼容模式" },
        host::preferGles, Modifier.background(Ink, RoundedCornerShape(16.dp)))
    if (state.activeGuest && state.preferGles && graphics.driver.isNotEmpty()) {
        Hint("上次绘制 · ${graphics.driver}")
    }
    if (state.virtioGpuAvailable) {
        Hint("来宾 virtio-gpu DRM 已连接 · 可供 Linux 图形应用使用")
    }
    if (state.activeGuest) {
        fun mark(value: Boolean) = if (value) "可用" else "未检测到"
        val native = when {
            state.nativeDisplayFailed -> "已回退兼容桌面"
            state.nativeDisplayActive -> "已启用"
            state.nativeDisplayAvailable -> "待启动验证"
            else -> "不可用"
        }
        Hint("来宾图形能力 · DRM ${mark(state.drmAvailable)} · EGL 用户态 ${mark(state.eglAvailable)}\n" +
            "Vulkan 用户态 ${mark(state.vulkanAvailable)} · 原生 Surface $native")
    }
    Hint("加速手机端的桌面合成和缩放。Linux 应用内的 3D 渲染仍由来宾处理。画面异常时可随时切换到兼容模式。")
}

@Composable
internal fun PerformancePanel(host: HostController) {
    val meter = host.performance
    var open by remember(meter) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ink)) {
        Row(Modifier.fillMaxWidth().semantics { stateDescription = if (open) "已展开" else "已收起" }
            .clickable { open = !open }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Mark(Glyph.Cpu, tint = Mint)
            Spacer(Modifier.width(10.dp))
            Text("性能统计", Modifier.weight(1f), color = TextMain)
            Text(if (open) "收起" else "查看", color = Mint, fontSize = 14.sp)
        }
        if (!open) return@Column
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val data by produceState(Readout(meter.snapshot()), meter, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                var time = SystemClock.elapsedRealtime()
                var cpu = Process.getElapsedCpuTime()
                var usage = host.networkUsage()
                while (isActive) {
                    val resident = withContext(Dispatchers.IO) {
                        runCatching {
                            File("/proc/self/status").useLines { lines ->
                                lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')
                                    ?.trim()?.substringBefore(' ')?.toLongOrNull()?.times(1024)
                            }
                        }.getOrNull()
                    }
                    val now = SystemClock.elapsedRealtime()
                    val dt = now - time
                    val total = Process.getElapsedCpuTime()
                    val current = host.networkUsage()
                    fun rate(a: Long?, b: Long?) =
                        if (dt < 500 || a == null || b == null) null else (b - a).coerceAtLeast(0) * 1000 / dt
                    value = Readout(meter.snapshot(), resident,
                        if (dt >= 500) (total - cpu) * 100 / dt else null,
                        rate(usage?.received, current?.received), rate(usage?.sent, current?.sent))
                    time = now
                    cpu = total
                    usage = current
                    delay(1000)
                }
            }
        }
        Readings(data)
    }
}

@Composable
private fun Readings(data: Readout) {
    val context = LocalContext.current
    fun duration(ms: Long?) = ms?.let { if (it < 1000L) "$it ms" else String.format(Locale.ROOT, "%.1f 秒", it / 1000.0) } ?: "—"
    fun size(value: Long) = Formatter.formatShortFileSize(context, value)
    fun decode(us: Long?) = us?.let { String.format(Locale.ROOT, "%.1f", it / 1000.0) } ?: "—"
    val s = data.stats
    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(when {
            s.separateDisplay && s.separateFiles -> "二进制传输 · 显示与文件回读各用独立通道"
            s.separateFiles -> "二进制传输 · 独立文件回读通道"
            s.separateDisplay -> "二进制传输 · 独立显示通道"
            s.binary -> "二进制传输 · 共享控制台"
            else -> "兼容传输 · 共享控制台"
        }, color = Mint, fontWeight = FontWeight.Medium, fontSize = 14.sp)
        Hint("准备 ${duration(s.preparingMs)}  ·  开机 ${duration(s.bootMs)}\n请求桌面到首帧 ${duration(s.desktopMs)}")
        if (s.frames > 0) {
            Hint("近一秒绘制 ${s.recentDraws} 帧  ·  累计接收 ${s.frames} 帧\n局部更新 ${s.patches} 次  ·  图像数据 ${size(s.imageBytes)}")
            Hint("解码与合成  P50 / P95\n${decode(s.decodeP50Us)} / ${decode(s.decodeP95Us)} ms")
            val gl = s.texture
            if (gl.swaps > 0) {
                Hint("GL 提交 ${gl.swaps} 次  ·  局部重绘 ${gl.clipped} 次\n纹理重建 ${gl.rebuilds} 次\n纹理上传 ${size(gl.bytes)}  ·  整帧等量 ${size(gl.fullBytes)}")
                Hint("纹理更新到提交  P50 / P95\n${decode(gl.submitP50Us)} / ${decode(gl.submitP95Us)} ms")
            }
            if (s.inputSamples > 0) {
                Hint("输入到后续绘制  P50 / P95\n${duration(s.nextDrawP50Ms)} / ${duration(s.nextDrawP95Ms)}")
            }
        }
        if (data.cpu != null) {
            Hint("安卓宿主 CPU ${data.cpu}%  ·  常驻内存 ${data.rss?.let(::size) ?: "—"}")
        }
        if (data.download != null && data.upload != null) {
            Hint("公网  ↓ ${size(data.download)}/s  ↑ ${size(data.upload)}/s")
        }
        Hint("CPU 按单核 100% 计算，宿主用量不含虚拟机进程。静止画面可降到 0 帧。耗时统计最近 120 个样本，后续绘制可能包含无关变化。")
    }
}
