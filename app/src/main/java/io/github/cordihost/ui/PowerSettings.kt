package io.github.cordihost.ui

import android.app.ActivityManager
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.*
import kotlinx.coroutines.delay

private val AwakeTime.label get() = when (this) {
    AwakeTime.NORMAL -> "省电"
    AwakeTime.HALF_HOUR -> "30 分钟"
    AwakeTime.TWO_HOURS -> "2 小时"
    AwakeTime.EIGHT_HOURS -> "8 小时"
}

@Composable
internal fun PowerAction(host: HostController, compact: Boolean = false) {
    val state by host.power.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    val color = when {
        state.failed -> Warm
        state.duration != AwakeTime.NORMAL -> Mint
        else -> Muted
    }
    if (compact) {
        IconAction(Glyph.Power, "锁屏运行", { open = true }, tint = color)
    } else {
        TextButton({ open = true }, Modifier.semantics { contentDescription = "锁屏运行" }) {
            Mark(Glyph.Power, Modifier.size(19.dp), color)
            Spacer(Modifier.width(6.dp))
            Text(when {
                state.failed -> "唤醒失败"
                state.awake -> "锁屏运行中"
                state.duration != AwakeTime.NORMAL -> state.duration.label
                else -> "锁屏运行"
            }, color = color, fontSize = 14.sp)
        }
    }
    if (open) {
        val hostState by host.state.collectAsStateWithLifecycle()
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("锁屏运行") },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    PowerControls(host, hostState)
                    HorizontalDivider(color = Line)
                    NotificationPreferences()
                }
            },
            confirmButton = { TextButton({ open = false }) { Text("完成") } }
        )
    }
}

@Composable
internal fun PowerControls(host: HostController, session: HostState) {
    val state by host.power.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val minutes by produceState(0L, state.until, lifecycle) {
        if (!state.awake) return@produceState
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val left = (state.until - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                value = (left + 59_999) / 60_000
                if (left == 0L) break
                delay((left - 1) % 60_000 + 1)
            }
        }
    }
    Indicator(when {
        session.phase == Phase.STOPPING -> "正在停止会话"
        state.failed -> "未能保持 CPU 唤醒，可重新选择时长"
        state.awake -> "锁屏运行中 · 剩余约 ${minutes.coerceAtLeast(1)} 分钟"
        state.attached -> "前台服务运行中 · 允许休眠"
        state.duration != AwakeTime.NORMAL -> "启动后生效 · ${state.duration.label}"
        else -> "仅对下一次会话生效"
    }, when {
        state.failed -> Warm
        state.awake || state.attached -> Mint
        else -> Muted
    })
    Choice(AwakeTime.entries, state.duration, { it.label }, host::awakeFor,
        Modifier.background(Ink, RoundedCornerShape(16.dp)), enabled = session.phase != Phase.STOPPING)
    Hint(if (state.awake)
        "再次选时长会重新计时。点「省电」可提前结束唤醒，Linux 会话继续保留。"
        else "切换应用时会话继续运行。编译或下载前可选时长，熄屏后保持 CPU 唤醒，耗电和发热会增加。到时自动恢复省电。")
    BatterySettings()
}

private data class BatteryPolicy(val restricted: Boolean, val optimized: Boolean, val saver: Boolean)

@Composable
private fun BatterySettings() {
    val context = LocalContext.current
    fun read(): BatteryPolicy {
        val manager = context.getSystemService(PowerManager::class.java)
        return BatteryPolicy(context.getSystemService(ActivityManager::class.java).isBackgroundRestricted,
            !manager.isIgnoringBatteryOptimizations(context.packageName), manager.isPowerSaveMode)
    }
    var policy by remember(context) { mutableStateOf(read()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { policy = read() }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(when {
            policy.restricted -> "系统限制后台运行"
            policy.optimized -> "受电池优化管理"
            else -> "已豁免电池优化"
        } + if (policy.saver) " · 系统省电中" else "", Modifier.weight(1f),
            color = if (policy.restricted || policy.saver) Warm else TextMain, fontSize = 14.sp)
        TextButton({
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
            val target = if (policy.restricted) details else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching { context.startActivity(target) }.recoverCatching { context.startActivity(details) }
                .onFailure { Toast.makeText(context, "请在系统设置中查看 CordiHost 的电池用量", Toast.LENGTH_SHORT).show() }
        }) {
            Text(if (policy.restricted) "应用设置" else "电池优化")
            Spacer(Modifier.width(5.dp))
            Mark(Glyph.External, Modifier.size(15.dp))
        }
    }
    Hint("深度休眠和厂商省电策略仍可能暂停任务或网络。强行停止应用会结束会话。")
}
