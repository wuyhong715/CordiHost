package io.github.cordihost.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.cordihost.host.*

private enum class Page { HOME, DETAILS, TERMINAL, DESKTOP, AGENT, WEB_UI }
private enum class Confirmation { STOP, FORCE, WIPE, ROOT }

@Composable
internal fun CordiHost(host: HostController, share: IncomingShare? = null, consumed: () -> Unit = {}) {
    val state by host.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var confirmation by rememberSaveable { mutableStateOf<Confirmation?>(null) }
    var openRun by rememberSaveable { mutableLongStateOf(-1L) }
    var startDesktop by rememberSaveable { mutableStateOf(false) }
    var appToOpen by rememberSaveable { mutableStateOf<String?>(null) }
    var webRule by remember { mutableStateOf<PreviewPort?>(null) }
    var webReturn by rememberSaveable { mutableStateOf(Page.HOME) }
    val launch = { desktop: Boolean, app: String? ->
        appToOpen = app
        if (state.phase == Phase.ACTIVE) {
            page = if (desktop && state.activeGuest) Page.DESKTOP else Page.TERMINAL
        } else {
            startDesktop = desktop
            host.start()
        }
    }
    val stop = { confirmation = if (state.ableToForceStop) Confirmation.FORCE else Confirmation.STOP }
    var agentReturn by rememberSaveable { mutableStateOf(Page.HOME) }
    val agent = { agentReturn = page; page = Page.AGENT }
    val openWeb = { rule: PreviewPort ->
        webRule = rule
        webReturn = page
        page = Page.WEB_UI
    }
    val back = {
        if (page == Page.DESKTOP) appToOpen = null
        page = when (page) {
            Page.DESKTOP -> Page.TERMINAL
            Page.AGENT -> agentReturn
            Page.WEB_UI -> webReturn
            else -> Page.HOME
        }
    }
    BackHandler(page != Page.HOME, onBack = back)
    LaunchedEffect(state.phase, state.runId) {
        if (state.phase == Phase.ACTIVE && openRun != state.runId) {
            openRun = state.runId
            page = if (startDesktop && state.activeGuest) Page.DESKTOP else Page.TERMINAL
            startDesktop = false
        }
        if (!state.busy || state.backend == Backend.NATIVE) {
            startDesktop = false
            appToOpen = null
        }
        if (!state.activeGuest && page == Page.DESKTOP) page = if (state.busy) Page.TERMINAL else Page.HOME
        if (page == Page.WEB_UI && (webRule == null || state.previews.none { it == webRule })) page = webReturn
        if (!state.busy && state.runId == 0L && page == Page.TERMINAL) page = Page.HOME
    }

    MaterialTheme(colorScheme = Palette) {
        Box(
            Modifier.fillMaxSize().background(if (page == Page.TERMINAL || page == Page.DESKTOP) Console else Ink)
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            when (page) {
                Page.HOME -> Home(
                    state, host, { page = Page.DETAILS }, launch, stop,
                    { confirmation = Confirmation.ROOT }, agent
                )
                Page.DETAILS -> Details(
                    state, host, back, { confirmation = Confirmation.WIPE }, { confirmation = Confirmation.ROOT }, openWeb
                )
                Page.TERMINAL -> TerminalPanel(state, host, back, { page = Page.DESKTOP }, stop, agent)
                Page.AGENT -> AgentScreen(host, state, back, openWeb)
                Page.DESKTOP -> DesktopPanel(state, host, back, agent, appToOpen) { appToOpen = null }
                Page.WEB_UI -> webRule?.let { LocalWebUiPanel(it, state, back) }
            }
        }
        if (confirmation == null) RequestDialogs(state, host, share, consumed) {
            if (page != Page.DESKTOP) page = Page.TERMINAL
        }
        confirmation?.let { action ->
            val (title, description) = when (action) {
                Confirmation.STOP -> "停止当前会话？" to if (state.backend != Backend.NATIVE)
                    "请先保存正在编辑的文件。系统会请求 Debian 关机，并保留虚拟磁盘。"
                    else "前台任务会结束，主目录中的文件会保留。"
                Confirmation.FORCE -> "强制停止虚拟机？" to "未写入磁盘的内容可能丢失，文件系统也可能损坏。"
                Confirmation.WIPE -> (if (state.software) "删除软件模拟磁盘？" else "删除 AVF 磁盘？") to
                    "此操作会永久删除该磁盘中的所有文件和已安装的软件，其他环境不受影响。下次启动将创建全新系统。"
                Confirmation.ROOT -> "使用当前的 Shizuku 服务？" to
                    "检测到 Shizuku 以 Root 身份运行。授权后，CordiHost 将用该身份检查 AVF、管理镜像和控制虚拟机。本机终端仍使用应用身份。"
            }
            AlertDialog(
                onDismissRequest = { confirmation = null }, title = { Text(title) }, text = { Text(description) },
                dismissButton = { TextButton({ confirmation = null }) { Text("取消") } },
                confirmButton = {
                    TextButton({
                        confirmation = null
                        when (action) {
                            Confirmation.STOP -> host.stop()
                            Confirmation.FORCE -> host.forceStop()
                            Confirmation.WIPE -> host.deleteDisk()
                            Confirmation.ROOT -> host.requestAccess()
                        }
                    }) {
                        Text(when (action) {
                            Confirmation.STOP -> "停止"
                            Confirmation.FORCE -> "强制停止"
                            Confirmation.WIPE -> "永久删除"
                            Confirmation.ROOT -> "允许本次使用"
                        }, color = if (action == Confirmation.ROOT) Mint else Alert)
                    }
                }
            )
        }
    }
}

@Composable
private fun Home(
    state: HostState, host: HostController, settings: () -> Unit, launch: (Boolean, String?) -> Unit,
    stop: () -> Unit, allowRoot: () -> Unit, agent: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 680.dp
        Column(
            Modifier.widthIn(max = 1000.dp).fillMaxSize().align(Alignment.TopCenter)
                .verticalScroll(rememberScrollState()).padding(horizontal = if (wide) 32.dp else 20.dp)
                .padding(top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Brand()
                Spacer(Modifier.weight(1f))
                PowerAction(host, compact = this@BoxWithConstraints.maxWidth < 370.dp)
                IconAction(Glyph.Gear, "环境设置", settings)
            }
            val workspace = @Composable {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    RuntimeCard(state, { launch(it, null) }, stop)
                    if (state.workstation || (!state.busy && !state.deleting &&
                            (state.selection == Backend.AVF || state.selection == Backend.SOFTWARE))) {
                        AppDock { id -> launch(true, id) }
                    }
                    Choice(
                        Preference.entries, state.preference, {
                            when (it) {
                                Preference.AUTO -> "自动"
                                Preference.AVF -> "仅 AVF"
                                Preference.SOFTWARE -> "软件模拟"
                                Preference.NATIVE -> "本机"
                            }
                        }, host::preference, enabled = !state.busy && !state.deleting
                    )
                    if (!state.busy && !state.deleting && state.selection !in listOf(Backend.SOFTWARE, Backend.AVF)) {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(Surface).clickable { host.preference(Preference.SOFTWARE) }.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Mark(Glyph.Desktop, Modifier.size(25.dp), Mint)
                            Column(Modifier.weight(1f).padding(horizontal = 13.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("使用 Debian 桌面", color = TextMain, fontWeight = FontWeight.Medium)
                                Text("软件模拟无需 Shizuku，速度较慢。", color = Muted, fontSize = 13.sp)
                            }
                            Mark(Glyph.Next, Modifier.size(17.dp), Muted)
                        }
                    }
                    if (state.error != null || state.fallback != null) {
                        Text(state.error ?: "AVF 启动失败，已使用本机终端。\n${state.fallback}",
                            color = if (state.error != null) Alert else Warm, fontSize = 14.sp)
                    }
                }
            }
            val checks = @Composable {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (state.software) {
                        Section("Debian 电脑") {
                            CapabilityRow(Glyph.Desktop, "图形桌面", "触屏 · 键鼠", true)
                            HorizontalDivider(color = Line)
                            CapabilityRow(Glyph.Cpu, "处理器", "软件模拟 · ${state.processorCount} 核", true)
                            HorizontalDivider(color = Line)
                            CapabilityRow(Glyph.Folder, "系统盘", if (state.disk == true) "已创建" else "应用私有空间", true)
                            Hint("无需 Shizuku。首次启动要解压系统，建议预留 3 GiB 以上。模拟运行较慢且耗电，卸载或清除数据会删除该磁盘。")
                        }
                    } else Prerequisites(state, host, allowRoot)
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surface)
                            .clickable(onClick = agent).padding(horizontal = 15.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Mark(Glyph.Link, tint = Mint)
                        Text("Agent 与目录", Modifier.weight(1f).padding(start = 12.dp), fontSize = 15.sp, color = TextMain)
                        Text(if (state.bridgeEnabled) "已连接" else "CLI · MCP", color = if (state.bridgeEnabled) Mint else Muted,
                            fontSize = 13.sp, modifier = Modifier.padding(end = 6.dp))
                        Mark(Glyph.Next, Modifier.size(17.dp), Muted)
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = settings)
                            .padding(horizontal = 5.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Mark(Glyph.Info, tint = Muted)
                        Text("资源配置与诊断", Modifier.weight(1f).padding(start = 12.dp), fontSize = 15.sp, color = Muted)
                        Mark(Glyph.Next, Modifier.size(17.dp), Muted)
                    }
                }
            }
            if (wide) Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Box(Modifier.weight(1f)) { workspace() }
                Box(Modifier.weight(1f)) { checks() }
            } else {
                workspace()
                checks()
            }
        }
    }
}

@Composable
private fun Brand() {
    Canvas(Modifier.size(29.dp)) {
        val path = androidx.compose.ui.graphics.Path()
        for (n in 2 downTo 0) {
            val mid = size.height * (.23f + .24f * n)
            path.reset()
            path.moveTo(0f, mid)
            path.lineTo(size.width / 2, mid - size.height * .22f)
            path.lineTo(size.width, mid)
            path.lineTo(size.width / 2, mid + size.height * .22f)
            path.close()
            drawPath(path, listOf(Mint, Color(0xFF48AF95), Color(0xFF32695F))[n])
        }
    }
    Spacer(Modifier.width(10.dp))
    Text("CordiHost", color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.7).sp)
}

@Composable
private fun RuntimeCard(state: HostState, launch: (Boolean) -> Unit, stop: () -> Unit) {
    val backend = if (state.busy) state.backend else state.selection
    val guest = backend == Backend.AVF || backend == Backend.SOFTWARE || backend == null && state.preference == Preference.AVF
    val active = state.phase == Phase.ACTIVE
    val callToAction = when {
        active -> if (guest) "进入桌面" else "进入终端"
        state.busy -> state.progress
        guest && backend != null -> "启动桌面"
        backend == Backend.NATIVE -> "打开终端"
        state.access == Access.REQUESTING -> "等待授权"
        state.probe.capability == Capability.CHECKING -> "正在检测"
        else -> "AVF 暂不可用"
    }
    val status = when (state.phase) {
        Phase.IDLE -> if (backend != null) "待启动" else "等待配置"
        Phase.PREPARING -> "准备中"
        Phase.BOOTING -> "启动中"
        Phase.ACTIVE -> "运行中"
        Phase.STOPPING -> "停止中"
        Phase.FAILED -> "会话已结束"
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF223F3B), Color(0xFF172D2D), Color(0xFF19272A))))
            .border(1.dp, Color(0xFF35534D), RoundedCornerShape(26.dp))
    ) {
        val small = maxWidth < 315.dp
        val illustration = Modifier.width(if (small) 109.dp else 151.dp).aspectRatio(180f / 166f)
            .align(Alignment.TopEnd).offset(x = if (small) 6.dp else 2.dp, y = 10.dp)
        if (guest) Computer(illustration) else Layers(illustration)
        Column(Modifier.fillMaxWidth().padding(if (small) 17.dp else 22.dp)) {
            Indicator(status, if (active) Mint else Color(0xFFB4CCC6))
            Spacer(Modifier.height(15.dp))
            Text(
                if (guest) "Debian 13" else if (backend != null) "本机终端" else "工作区",
                Modifier.fillMaxWidth(.64f), color = TextMain, fontSize = if (small) 25.sp else 29.sp,
                lineHeight = 37.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.6).sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                when {
                    state.software -> "软件模拟  ·  ARM64"
                    guest -> "自托管 AVF  ·  ARM64"
                    backend == null -> "自动选择环境"
                    else -> "${state.localShell}  ·  PTY"
                },
                color = Color(0xFFB8CFCC), fontSize = 14.sp
            )
            Spacer(Modifier.height(32.dp))
            Text(
                when {
                    guest -> "独立内核  ·  ${state.memory} MiB 内存  ·  ${state.volumeGiB} GiB 磁盘"
                    backend == null -> "优先使用设备的虚拟化能力"
                    else -> "共享 Android 内核  ·  应用权限运行"
                }, color = Color(0xFFC3D6D3), fontSize = 13.sp, lineHeight = 20.sp
            )
            state.installPercent?.let { done ->
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(progress = { done / 100f }, modifier = Modifier.fillMaxWidth(),
                    color = Mint, trackColor = Line)
            }
            Spacer(Modifier.height(17.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { launch(guest) },
                    enabled = active || (!state.busy && backend != null && !state.deleting),
                    modifier = Modifier.weight(1f).heightIn(min = 54.dp), shape = RoundedCornerShape(15.dp),
                    colors = ButtonDefaults.buttonColors(disabledContainerColor = Color(0xFF304B47),
                        disabledContentColor = Color(0xFFCCDEDB))
                ) {
                    if (state.busy && !active) CircularProgressIndicator(
                        Modifier.size(16.dp), color = Mint, strokeWidth = 2.dp
                    ) else Mark(if (guest) Glyph.Desktop else Glyph.Terminal, Modifier.size(19.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(callToAction, fontSize = if (state.busy && !active) 14.sp else 16.sp,
                        lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                }
                if (state.busy && (state.phase != Phase.STOPPING || state.ableToForceStop)) {
                    IconAction(Glyph.Stop, "停止会话", stop,
                        Modifier.size(54.dp).background(Color(0xFF384747), RoundedCornerShape(15.dp)), Alert)
                }
            }
            if (guest && state.busy && !active && state.phase != Phase.STOPPING) {
                Text(if (state.installPercent != null)
                    "首次启动需要解压和校验系统，下次将直接使用这块磁盘。"
                    else if (state.software) "正在用手机处理器模拟 ARM64，启动可能需要几分钟。" else "正在等待 Linux 控制台就绪。",
                    Modifier.padding(top = 12.dp), color = Muted, fontSize = 13.sp, lineHeight = 20.sp)
            }
            if (guest && backend != null && (active || !state.busy)) {
                TextButton({ launch(false) }, Modifier.fillMaxWidth().padding(top = 6.dp),
                    enabled = !state.deleting, shape = RoundedCornerShape(12.dp)) {
                    Mark(Glyph.Terminal, Modifier.size(19.dp))
                    Spacer(Modifier.width(9.dp))
                    Text(if (active) "进入终端" else "启动到终端")
                }
            }
        }
    }
}

@Composable
private fun Prerequisites(state: HostState, host: HostController, allowRoot: () -> Unit) {
    val context = LocalContext.current
    val access = state.access
    val vm = state.probe.capability
    val shizuku = when (access) {
        Access.MISSING -> "未安装"
        Access.OFFLINE -> "服务未运行"
        Access.OUTDATED -> "需要 v13 或更新版本"
        Access.REQUESTING -> "等待确认"
        Access.DENIED -> "未获授权"
        Access.NEEDS_CONSENT -> "等待授权"
        Access.GRANTED -> "已授权"
        Access.ROOT_CONSENT -> "等待确认 Root 服务"
        Access.FAILED -> "连接失败"
    }
    val avf = when (vm) {
        Capability.UNCHECKED -> "授权后检测"
        Capability.CHECKING -> "正在检测"
        Capability.OLD_ANDROID -> "需要 Android 15+"
        Capability.WRONG_ABI -> "需要 ARM64 宿主"
        Capability.NO_IMAGE -> "未包含镜像"
        Capability.NO_TOOL -> "缺少 vm 工具"
        Capability.NO_VM -> "设备不支持"
        Capability.PROTECTED_ONLY -> "仅支持受保护的虚拟机"
        Capability.PERMISSION -> "系统限制自定义虚拟机"
        Capability.UNAVAILABLE -> "检测失败"
        Capability.CUSTOM_CANDIDATE -> if (state.activeGuest && state.backend == Backend.AVF) "已启动" else "可尝试启动"
    }
    val install = access == Access.MISSING || access == Access.OUTDATED
    val canRun = vm == Capability.CUSTOM_CANDIDATE
    val instruction = when {
        vm == Capability.OLD_ANDROID || vm == Capability.WRONG_ABI -> "自托管 AVF 需要 Android 15 及以上的 ARM64 设备。本机可使用软件模拟桌面或兼容终端。"
        install -> "安装并启动 Shizuku 后，返回这里授权，即可检测自定义虚拟机支持情况。"
        access == Access.OFFLINE -> "请先在 Shizuku 中启动服务，然后返回这里。"
        access == Access.DENIED -> "可重新申请授权。若未弹出提示，请在 Shizuku 的应用管理中允许 CordiHost。"
        access == Access.ROOT_CONSENT -> "当前服务以 Root 身份运行，需要额外确认。"
        access == Access.REQUESTING -> "请在 Shizuku 弹窗中确认授权。"
        access == Access.GRANTED && canRun && !state.activeGuest -> "已检测到非保护虚拟化能力。首次启动会校验镜像并创建磁盘，建议预留 3 GiB 以上。"
        access == Access.GRANTED && !canRun && vm != Capability.CHECKING -> "系统未通过 AVF 检测。可使用本机终端，详细信息见诊断。"
        else -> null
    }
    Section("自托管 AVF") {
        CapabilityRow(Glyph.Key, "Shizuku", shizuku, access == Access.GRANTED)
        HorizontalDivider(color = Line)
        CapabilityRow(Glyph.Cpu, "虚拟化", avf, canRun)
        if (instruction != null) Text(instruction, fontSize = 14.sp, lineHeight = 22.sp, color = Muted)
        if (!state.busy && (vm != Capability.OLD_ANDROID && vm != Capability.WRONG_ABI || access == Access.DENIED || access == Access.ROOT_CONSENT)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (access != Access.GRANTED && access != Access.REQUESTING) {
                    OutlinedButton(
                        onClick = {
                            when {
                                install -> context.openShizukuWebsite()
                                access == Access.OFFLINE -> context.openPackage(RuntimePolicy.SHIZUKU_PACKAGE)
                                access == Access.ROOT_CONSENT -> allowRoot()
                                else -> host.requestAccess()
                            }
                        },
                        border = BorderStroke(1.dp, Color(0xFF41625B)), shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(when {
                            install -> "获取 Shizuku"
                            access == Access.OFFLINE -> "打开 Shizuku"
                            access == Access.ROOT_CONSENT -> "确认服务"
                            else -> "申请授权"
                        })
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(host::refresh, enabled = vm != Capability.CHECKING) {
                    Mark(Glyph.Refresh, Modifier.size(17.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("重新检测")
                }
            }
        }
    }
}

@Composable
private fun CapabilityRow(glyph: Glyph, label: String, text: String, ready: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Mark(glyph, tint = Muted)
        Text(label, Modifier.padding(start = 12.dp), color = TextMain, fontWeight = FontWeight.Medium, fontSize = 15.sp)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Text(text, color = if (ready) Mint else Muted, fontSize = 14.sp)
        }
    }
}

@Composable
private fun Details(
    state: HostState, host: HostController, back: () -> Unit, wipe: () -> Unit, allowRoot: () -> Unit,
    openWeb: (PreviewPort) -> Unit
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconAction(Glyph.Back, "返回工作区", back)
            Text("环境设置", color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            VmResources(state, host::memory, host::diskSize, host::cpu, host::networkMode, wipe, host::networkUsage,
                host::softwareVirtioGpu, host::avfGfxstream)
            Section("桌面图形") {
                GraphicsControls(host, state)
                if (state.activeGuest) PerformancePanel(host)
            }
            PreviewSection(state, host::addPreview, host::removePreview, openWeb = openWeb)
            Prerequisites(state, host, allowRoot)
            Section("锁屏运行") {
                PowerControls(host, state)
                HorizontalDivider(color = Line)
                NotificationPreferences()
            }
            Section("兼容终端") {
                Text("提供 BusyBox、Git、curl 和 ripgrep（rg）。主目录保存在应用私有空间，与 Debian 磁盘分开。命令使用应用权限，可通过手机网络联网。",
                    color = Muted, fontSize = 14.sp, lineHeight = 22.sp)
                if (state.hasTermux) TextButton({ context.openPackage("com.termux") }) {
                    Text("打开 Termux"); Spacer(Modifier.width(6.dp)); Mark(Glyph.External)
                }
                if (state.hasX11) TextButton({ context.openPackage("com.termux.x11") }) {
                    Text("打开 Termux:X11"); Spacer(Modifier.width(6.dp)); Mark(Glyph.External)
                }
            }
            Section("设备诊断") {
                SelectionContainer {
                    Text(buildString {
                        appendLine("${Build.MANUFACTURER} · ${Build.MODEL}")
                        appendLine("Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT}")
                        appendLine("内核  ${android.system.Os.uname().machine}")
                        appendLine("应用 ABI  ${Build.SUPPORTED_ABIS.joinToString()}")
                        appendLine("Shizuku  ${state.access}")
                        append("AVF  ${state.probe.capability}")
                        for (line in listOf(state.probe.detail, state.fallback, state.error, state.diagnostic)) {
                            if (!line.isNullOrBlank()) append("\n\n${line.trim()}")
                        }
                    }, fontFamily = FontFamily.Monospace, color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
            Text("CordiHost  0.5.0", fontSize = 13.sp, color = Muted, modifier = Modifier.padding(bottom = 24.dp))
        }
    }
}

/** Optional. Never compete with the initial Shizuku consent dialog. */
@Composable
internal fun NotificationPreferences() {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(NotificationManager::class.java) }
    fun enabled() = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(SessionService.CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    var allowed by remember { mutableStateOf(enabled()) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        asked = true
        allowed = enabled()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { allowed = enabled() }
    val canRequest = Build.VERSION.SDK_INT >= 33 && !allowed && !asked &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Indicator(if (allowed) "会话通知已开启" else "会话通知未开启", if (allowed) Mint else Muted, Modifier.weight(1f))
            TextButton({
                if (canRequest) {
                    request.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    runCatching { context.startActivity(settings) }.onFailure {
                        Toast.makeText(context, "请在系统设置中管理 CordiHost 通知", Toast.LENGTH_SHORT).show()
                    }
                }
            }) { Text(if (canRequest) "允许通知" else "通知设置") }
        }
        Text("允许通知后，可从通知栏返回会话、恢复省电或停止会话。关闭通知仍可使用工作区。",
            color = Muted, fontSize = 14.sp, lineHeight = 22.sp)
    }
}

private fun Context.openShizukuWebsite() {
    runCatching {
        startActivity(Intent(Intent.ACTION_VIEW, "https://shizuku.rikka.app/zh-hans/download/".toUri()))
    }.onFailure { Toast.makeText(this, "请用浏览器访问 shizuku.rikka.app", Toast.LENGTH_LONG).show() }
}

private fun Context.openPackage(name: String) {
    runCatching { startActivity(checkNotNull(packageManager.getLaunchIntentForPackage(name))) }
        .onFailure { Toast.makeText(this, "无法打开应用，请检查安装状态", Toast.LENGTH_SHORT).show() }
}
