package io.github.cordihost.ui

import android.content.Context
import android.content.res.Configuration
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.graphics.withTranslation
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.cordihost.host.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private enum class DesktopSheet { APPS, WINDOWS, SETTINGS, CLIPBOARD }

@Composable
internal fun DesktopPanel(
    state: HostState, host: HostController, back: () -> Unit, agent: () -> Unit,
    initialApp: String?, consumed: () -> Unit
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val preferences = remember(context) { context.getSharedPreferences("display", Context.MODE_PRIVATE) }
    var selection by remember { mutableStateOf(DesktopMode.entries.firstOrNull {
        it.name == preferences.getString("mode", null)
    }) }
    var pad by remember { mutableStateOf(preferences.getBoolean("pad", false)) }
    val config = LocalConfiguration.current
    val portrait = config.orientation == Configuration.ORIENTATION_PORTRAIT
    val mode = if (!state.workstation) DesktopMode.STANDARD else selection ?:
        DesktopMode.automatic(config.screenWidthDp, config.screenHeightDp)
    // Only the geometry selects UI branches. Pixel updates invalidate the
    // Android view directly; the toolbar, keyboard and dock stay composed.
    val geometry by remember(host) {
        host.desktop.map { frame -> frame?.let { it.width to it.height } }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = host.desktop.value?.let { it.width to it.height })
    val ready = geometry?.let { mode.matches(it.first, it.second) } == true
    // A capability advertises the supported profile. Xorg still confirms it
    // at runtime, and a failure switches back to the frame transport.
    val nativeDisplay = state.nativeDisplayAvailable && !state.nativeDisplayFailed
    val surfaceReady = nativeDisplay || ready
    var surface by remember { mutableStateOf<DesktopSurface?>(null) }
    var sheet by rememberSaveable(state.runId) { mutableStateOf<DesktopSheet?>(null) }
    var input by rememberSaveable(state.runId) { mutableStateOf(false) }
    var draft by rememberSaveable(state.runId) { mutableStateOf("") }
    var opening by rememberSaveable(state.runId) {
        // The first frame can show only wallpaper while IceWM and XTerm
        // are starting. Returning to an empty desktop later is valid.
        mutableStateOf<String?>(if (state.workstation && geometry == null && initialApp == null) "desktop" else null)
    }
    var immersive by rememberSaveable(state.runId) { mutableStateOf(false) }

    fun open(which: DesktopSheet?) {
        if (input) keyboard?.hide()
        input = false
        sheet = which
    }
    fun launch(id: String) {
        if (id != opening && host.launchApp(id)) opening = id
        surface?.requestFocus()
    }
    fun fullScreen() {
        open(null)
        immersive = true
        Toast.makeText(context, "按返回键或点顶部按钮显示工具栏", Toast.LENGTH_SHORT).show()
    }
    BackHandler(enabled = input || immersive) {
        if (input) open(null) else immersive = false
    }
    // Incoming Android shares can arrive with the toolbar hidden or another
    // dialog on screen. Restore the file button so import progress is visible.
    LaunchedEffect(host, state.runId) {
        host.exchange.state.collect {
            if (it.show) {
                immersive = false
                open(null)
            }
        }
    }
    ImmersiveBars(immersive)
    LaunchedEffect(lifecycle, ready, initialApp, state.workstation) {
        if (!ready || initialApp == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            withFrameNanos { }
            if (state.workstation) launch(initialApp)
            else Toast.makeText(context, "旧系统盘不支持桌面应用快捷方式", Toast.LENGTH_LONG).show()
            consumed()
        }
    }
    LaunchedEffect(lifecycle, mode, state.workstation, nativeDisplay) {
        if (nativeDisplay) {
            // Queue the selected mode before the first FRAME. The guest
            // applies VIEW before opening Xorg, so native scanout and input
            // coordinates use the same desktop geometry as the fallback path.
            host.desktopMode(mode)
            // The first frame command starts the guest Xorg profile. Native
            // Surface consumes the resulting scanout and ignores the pixels.
            host.requestFrame(true)
            host.desktopHidden()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            host.desktopMode(mode)
            var force = true
            var checks = 0
            try {
                while (isActive) {
                    if (++checks % 60 == 0 && host.desktop.value?.let { !mode.matches(it.width, it.height) } == true) {
                        host.desktopMode(mode)
                        force = true
                    }
                    host.requestFrame(force)
                    force = false
                    if (state.workstation) host.awaitNextFrame() else delay(170L)
                }
            } finally {
                host.desktopHidden()
            }
        }
    }
    LaunchedEffect(lifecycle, surface, mode, state.workstation, pad, nativeDisplay) {
        val view = surface ?: return@LaunchedEffect
        if (nativeDisplay) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            host.desktop.collect { image ->
                if (image != null && mode.matches(image.width, image.height)) {
                    view.show(image, state.workstation, pad)
                }
            }
        }
    }
    LaunchedEffect(surface, input, sheet, immersive) {
        if (!input && sheet == null) surface?.requestFocus()
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 230.dp
        val wide = maxWidth >= 530.dp
        val showSize = maxWidth >= 710.dp
        val dock = portrait && maxHeight >= 580.dp && maxWidth >= 300.dp
        Column(Modifier.fillMaxSize()) {
            if (!immersive) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).background(Surface)
                    .padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconAction(Glyph.Back, "返回终端", { keyboard?.hide(); back() })
                    if (state.workstation) {
                        IconAction(Glyph.Apps, "桌面应用", { open(DesktopSheet.APPS) }, tint = Mint)
                        IconAction(Glyph.Windows, "切换窗口", { open(DesktopSheet.WINDOWS) })
                    }
                    IconAction(Glyph.Keyboard, "桌面输入", {
                        if (input) open(null) else input = true
                    }, tint = if (input) Mint else TextMain)
                    if (host.activeFiles != null) {
                        FileAction(host.exchange, state.runId, host.activeFiles?.modern == true,
                            viewShare = if (state.workstation) ({ open(null); launch("share") }) else null,
                            viewDocument = if (!state.desktopDocuments) null else { folder, file ->
                                val viewer = host.openSharedDocument(state.runId, folder, file)
                                if (viewer == null) {
                                    Toast.makeText(context, "无法打开，请刷新文件列表后再试", Toast.LENGTH_SHORT).show()
                                } else {
                                    open(null)
                                    opening = viewer.id
                                    surface?.requestFocus()
                                }
                            })
                    }
                    if (wide) {
                        if (state.workstation) IconAction(Glyph.Paste, "剪贴板", { open(DesktopSheet.CLIPBOARD) })
                        IconAction(Glyph.Pad, "触控板模式", {
                            pad = !pad
                            preferences.edit { putBoolean("pad", pad) }
                            surface?.requestFocus()
                        }, tint = if (pad) Mint else Muted)
                        IconAction(Glyph.Expand, "适应屏幕", { surface?.fit() })
                    }
                    IconAction(Glyph.Gear, "桌面设置", { open(DesktopSheet.SETTINGS) })
                    IconAction(Glyph.Maximize, "全屏", ::fullScreen)
                    if (showSize) {
                        Text(mode.label, modifier = Modifier.padding(horizontal = 15.dp),
                            fontSize = 13.sp, color = Muted)
                        Text(if (pad) "触控板" else "触屏", fontSize = 13.sp, color = Mint)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
                if (surfaceReady) {
                    AndroidView(
                        factory = { DesktopSurface(it, host).also { created -> surface = created } },
                        modifier = Modifier.fillMaxSize().semantics { contentDescription = "Linux 桌面" },
                        update = {
                            it.accelerate(state.preferGles && !nativeDisplay)
                            it.nativeDisplay(nativeDisplay)
                            it.trackpad(pad)
                        },
                        onRelease = { if (surface === it) surface = null }
                    )
                } else {
                    // Keep the last image visible through a RandR change.
                    // A passive bitmap cannot send taps to old coordinates.
                    val current = host.desktop.value
                    if (current != null) {
                        Canvas(Modifier.fillMaxSize().alpha(.58f)) {
                            val scale = minOf(size.width / current.width, size.height / current.height)
                            drawIntoCanvas {
                                it.nativeCanvas.withTranslation((size.width - current.width * scale) / 2,
                                    (size.height - current.height * scale) / 2) {
                                    scale(scale, scale)
                                    current.draw(this, null)
                                }
                            }
                        }
                    }
                    Column(Modifier.clip(RoundedCornerShape(14.dp)).background(Console.copy(alpha = .93f))
                        .padding(horizontal = 22.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 3.dp)
                        Text(if (current == null) "正在启动 Debian 桌面…" else "正在调整到 ${mode.label}…",
                            color = Muted, fontSize = 14.sp)
                    }
                }
                if (surfaceReady && state.desktopError == null) opening?.let { id ->
                    LaunchIndicator(id, host, Modifier.align(Alignment.BottomCenter)) { opening = null }
                }
                state.desktopError?.let { message ->
                    Text("$message  ·  点按刷新", color = Warm, fontSize = 14.sp,
                        modifier = Modifier.align(Alignment.BottomCenter).background(Surface)
                            .clickable { host.clearDesktopError(); host.desktopMode(mode); host.requestFrame(true) }
                            .padding(12.dp))
                }
            }
            if (input) {
                DesktopInput(host, state.workstation, compact, draft) { draft = it }
            } else if (!immersive && dock) {
                if (state.workstation) {
                    AppDock(::launch)
                    Text(if (pad) "滑动移动指针  ·  轻点左键  ·  两指滚动"
                        else "轻点左键  ·  长按右键  ·  双指缩放或滚动",
                        color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(8.dp))
                } else {
                    Text("旧镜像  ·  固定分辨率和英文输入", color = Warm, fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(10.dp))
                }
            }
        }
        if (immersive) {
            IconAction(Glyph.More, "显示工具栏", { immersive = false },
                Modifier.align(Alignment.TopCenter).size(44.dp, 28.dp)
                    .background(Console.copy(alpha = .56f), RoundedCornerShape(bottomStart = 12.dp, bottomEnd = 12.dp)))
        }
    }
    when (sheet) {
        DesktopSheet.APPS, DesktopSheet.WINDOWS ->
            DesktopChooser(sheet == DesktopSheet.WINDOWS, host, { open(null) }, ::launch)
        DesktopSheet.CLIPBOARD -> DesktopClipboard(host, state.runId) { open(null) }
        DesktopSheet.SETTINGS -> DesktopSettings(
            host, state, mode, selection, pad,
            select = {
                selection = it
                preferences.edit { putString("mode", it?.name) }
                surface?.fit()
                open(null)
            },
            touchpad = {
                pad = it
                preferences.edit { putBoolean("pad", pad) }
            },
            fit = { surface?.fit(); open(null) },
            zoom = { surface?.zoomIn(); open(null) },
            clipboard = { open(DesktopSheet.CLIPBOARD) },
            agent = { open(null); agent() },
            refresh = { host.desktopMode(mode); host.requestFrame(true); open(null) },
            close = { open(null) }
        )
        null -> Unit
    }
}

@Composable
internal fun ImmersiveBars(enabled: Boolean) {
    val activity = LocalActivity.current ?: return
    DisposableEffect(activity, enabled) {
        val window = activity.window
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val old = bars.systemBarsBehavior
        if (enabled) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (enabled) {
                bars.systemBarsBehavior = old
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}

@Composable
private fun DesktopSettings(
    host: HostController, state: HostState, mode: DesktopMode, selection: DesktopMode?, pad: Boolean,
    select: (DesktopMode?) -> Unit, touchpad: (Boolean) -> Unit, fit: () -> Unit,
    zoom: () -> Unit, clipboard: () -> Unit, agent: () -> Unit, refresh: () -> Unit, close: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close, title = { Text("桌面设置") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.workstation) {
                    Box {
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ink)
                            .clickable { expanded = true }.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("分辨率", Modifier.weight(1f), color = TextMain)
                            Text((if (selection == null) "自动  " else "") + mode.label, color = Mint)
                            Mark(Glyph.Next, Modifier.size(16.dp), Muted)
                        }
                        DropdownMenu(expanded, { expanded = false }) {
                            DropdownMenuItem(text = { Text("自动适应横竖屏") }, onClick = { select(null) })
                            for (size in DesktopMode.entries) {
                                DropdownMenuItem(text = { Text(size.label) }, onClick = { select(size) },
                                    trailingIcon = { if (size == selection) Mark(Glyph.Check, tint = Mint) })
                            }
                        }
                    }
                } else Hint("旧系统盘仅支持 1024 × 640 和英文输入。请先备份文件，再切换到新版系统盘。")
                Choice(listOf(false, true), pad, { if (it) "触控板" else "直接触屏" }, touchpad,
                    modifier = Modifier.background(Ink, RoundedCornerShape(16.dp)))
                Hint(if (pad) "滑动移动指针，轻点左键，长按右键。双击并按住可拖动。"
                    else "轻点左键，长按后松开为右键。按住拖动可以选中文字或移动窗口。")
                Hint("双指上下滚动，捏合缩放，放大后双指平移。鼠标随时可用。点击桌面即可用外接键盘，手机键盘可从工具栏打开。")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(fit, Modifier.weight(1f)) { Text("适应屏幕") }
                    OutlinedButton(zoom, Modifier.weight(1f)) { Text("放大") }
                }
                if (state.workstation) {
                    Button(clipboard, Modifier.fillMaxWidth()) {
                        Mark(Glyph.Paste)
                        Spacer(Modifier.width(8.dp))
                        Text("剪贴板")
                    }
                    Hint("中文输入通过 Linux 剪贴板粘贴，会覆盖其中的文本。高分辨率会增加传输量和耗电。")
                    HorizontalDivider(color = Line)
                    Text("外接键盘快捷键", color = TextMain)
                    Hint("按住 Ctrl + Alt，再按 T 打开终端、E 打开文件、M 编辑文本、A 查看全部应用、P 查看任务。")
                    if ("pointer-v2" in state.guestCapabilities) {
                        Hint("按住 Ctrl 点选多个文件，按住 Shift 选择连续文件。部分系统快捷键由 Android 处理。")
                    }
                }
                GraphicsControls(host, state)
                PerformancePanel(host)
                PowerAction(host)
                if (state.bridgeAvailable) {
                    OutlinedButton(agent, Modifier.fillMaxWidth()) {
                        Mark(Glyph.Link)
                        Spacer(Modifier.width(8.dp))
                        Text("Agent 与目录")
                    }
                }
            }
        },
        dismissButton = { TextButton(refresh) { Text("刷新画面") } },
        confirmButton = { TextButton(close) { Text("完成") } }
    )
}
