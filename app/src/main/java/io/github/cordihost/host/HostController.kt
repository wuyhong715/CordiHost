package io.github.cordihost.host

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.view.Surface
import androidx.core.content.edit
import io.github.cordihost.agent.AgentBridge
import io.github.cordihost.agent.AgentEndpoint
import io.github.cordihost.agent.FolderGrant
import io.github.cordihost.agent.LinuxMcpProtocol
import io.github.cordihost.agent.McpHttpServer
import io.github.cordihost.avf.IVirtualMachineHost
import io.github.cordihost.avf.GuestStore
import io.github.cordihost.avf.GuestAssetStore
import io.github.cordihost.avf.ShizukuAccess
import io.github.cordihost.avf.VmAccess
import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.DirectPreview
import io.github.cordihost.terminal.GuestSession
import io.github.cordihost.terminal.GuestNetwork
import io.github.cordihost.terminal.LocalSession
import io.github.cordihost.terminal.ProotSession
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.Session
import io.github.cordihost.terminal.SharedFile
import io.github.cordihost.terminal.TerminalHistory
import io.github.cordihost.terminal.TerminalTabs
import io.github.cordihost.terminal.WireMode
import io.github.cordihost.terminal.WorkspaceFiles
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class HostController(
    private val context: Context,
    private val machine: String = Os.uname().machine,
    accessFactory: (Context, (Access) -> Unit, () -> Unit) -> VmAccess = ::ShizukuAccess
) {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    internal val power = SessionPower(scope, SystemClock::elapsedRealtime)
    private val prefs = context.getSharedPreferences("host", Context.MODE_PRIVATE)
    private val log = HostLog(context)
    private val initialNetwork = RuntimePolicy.networkMode(prefs.getString("network", null),
        prefs.contains("diskId"), prefs.getBoolean("https", false))
    private val instance = prefs.getString("diskId", null) ?: UUID.randomUUID().toString().replace("-", "")
        .also { prefs.edit { putString("diskId", it) } }
    private val legacySoftwareMode = prefs.getString("mode", null) == "SOFTWARE"
    private val legacySoftwareConfig = legacySoftwareMode || prefs.contains("softwareDisk") ||
        prefs.contains("softwareCpu") || prefs.contains("softwareVirtioGpu")
    private val legacySoftwareDisk = File(context.noBackupFilesDir,
        "cordihost-${context.applicationInfo.uid}-$instance").exists()
    private val current = MutableStateFlow(
        HostState(
            networkMode = initialNetwork,
            preferGles = prefs.getBoolean("preferGles", true),
            avfGfxstream = prefs.getBoolean("avfGfxstream", false),
            deviceMemoryMiB = ActivityManager.MemoryInfo().also {
                context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
            }.totalMem.div(1024 * 1024).toInt(),
            cpuCount = configuredCpus(1),
            diskGiB = prefs.getInt("diskGiB", 16).takeIf { it in RuntimePolicy.diskChoices } ?: 16,
            preference = if (legacySoftwareMode) Preference.PROOT
                else Preference.entries.firstOrNull { it.name == prefs.getString("mode", "") } ?: Preference.AUTO,
            memory = prefs.getInt("memory", 1536).takeIf { it in RuntimePolicy.memoryChoices } ?: 1536
        )
    )
    val state = current.asStateFlow()
    private val terminals = TerminalTabs()
    internal val tabs = terminals.view
    val terminal: TerminalHistory get() = tabs.value.history
    @Volatile private var foreground = false
    private var probeJob: Job? = null
    private var probedAt: Long? = null
    private var service: IVirtualMachineHost? = null
    @Volatile private var session: Session? = null
    private val display = DesktopLink({ session?.send(it) == true }) { message ->
        current.update { if (it.desktopError == message) it else it.copy(desktopError = message) }
    }
    internal val desktop = display.image
    internal val performance get() = display.performance
    internal val windows = display.windows
    @Volatile private var network: GuestNetwork? = null
    /** Loopback forwarding used by PRoot and other direct-network guests. */
    @Volatile private var directPreview: DirectPreview? = null
    private var serviceStarting: CompletableDeferred<Unit>? = null
    internal val activeFiles: WorkspaceFiles?
        get() = if (current.value.phase == Phase.ACTIVE) session?.files else null
    internal val exchange = DocumentExchange(context, scope, { foreground }) { run ->
        if (current.value.runId == run) activeFiles else null
    }
    internal fun networkUsage() = network?.usage()
    internal val agent = AgentBridge(context, { current.value }, { activeFiles }, { foreground }, ::networkUsage) { guest ->
        withContext(Dispatchers.Main.immediate) {
            current.value.previews.firstOrNull { it.guest == guest }
                ?: bindPreview(PreviewPort(if (guest >= 1024) guest else 8000 + guest, guest))
        }
    }
    internal val mcpServer = McpHttpServer(context)
    private var timeout: Job? = null
    private var permissionTimer: Job? = null
    @Volatile private var reason: String? = null
    @Volatile private var userStopped = false
    private val access = accessFactory(context, ::permissionChanged, ::connectionLost)

    init {
        if (legacySoftwareConfig || legacySoftwareDisk) {
            // Software TCG disks are intentionally discarded on upgrade. They
            // cannot be mounted by PRoot and may occupy several GiB.
            runCatching { GuestStore(context, instance, context.noBackupFilesDir).delete() }
            prefs.edit {
                if (legacySoftwareMode) putString("mode", Preference.PROOT.name)
                remove("softwareDisk")
                remove("softwareCpu")
                remove("softwareVirtioGpu")
            }
            log.event(null, "migration", "removed legacy software disk", mapOf("instance" to instance))
        }
        log.event(null, "controller", "created", mapOf(
            "model" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "androidApi" to Build.VERSION.SDK_INT,
            "machine" to machine,
            "preference" to current.value.preference.name
        ))
        if (!prefs.contains("network")) prefs.edit { putString("network", initialNetwork.name) }
        access.listen()
    }

    fun visible(visible: Boolean) {
        if (!visible) {
            display.cancelClipboard()
            if (foreground && current.value.workstation) desktopInput("reset")
        }
        foreground = visible
        access.foreground(visible)
        if (visible) {
            power.refresh()
            current.update {
                it.copy(
                    hasTermux = launchedByPackage("com.termux"),
                    hasX11 = launchedByPackage("com.termux.x11")
                )
            }
        }
    }

    private fun launchedByPackage(name: String) = context.packageManager.getLaunchIntentForPackage(name) != null

    private fun configuredCpus(limit: Int): Int {
        val previous = if (prefs.getBoolean("matchHost", true)) RuntimePolicy.MATCH_HOST else 1
        return prefs.getInt("cpuCount", previous).takeIf { it in RuntimePolicy.MATCH_HOST..limit } ?: 1
    }

    fun refresh() {
        probedAt = null
        access.refresh()
    }

    fun requestAccess() = access.request()

    private fun permissionChanged(value: Access) {
        log.event(current.value.runId, "permission", "state=${value.name}")
        current.update { it.copy(access = value) }
        permissionTimer?.cancel()
        if (value == Access.REQUESTING) {
            permissionTimer = scope.launch {
                delay(61000)
                if (foreground) refresh()
            }
        }
        if (value != Access.GRANTED) {
            probedAt = null
            probeJob?.cancel()
            if (current.value.backend?.isAvf == true && current.value.busy) connectionLost()
            current.update {
                it.copy(probe = initialProbe() ?: Probe(Capability.UNCHECKED), diskCapacity = null,
                    fixedCpuLimit = 1, cpuCount = configuredCpus(1))
            }
            releaseIfIdle()
        } else if (foreground && !current.value.busy && !current.value.deleting) {
            if (probedAt?.let { SystemClock.elapsedRealtime() - it < 60000 } != true) probe()
        }
    }

    private fun releaseIfIdle() {
        val state = current.value
        if (state.deleting || state.busy && state.backend?.isAvf == true) return
        service = null
        access.releaseService()
    }

    private fun connectionLost() {
        log.event(current.value.runId, "permission", "Shizuku connection lost")
        probedAt = null
        service = null
        probeJob?.cancel()
        if (current.value.backend?.isAvf == true && current.value.busy) {
            reason = "Shizuku 已断开，虚拟机连接中止"
            closeSession()
        }
        current.update { it.copy(probe = Probe(Capability.UNAVAILABLE, "Shizuku 服务已断开"), diskCapacity = null) }
    }

    // Android's ABI list may include translated binaries. Only the host kernel
    // architecture can determine whether crosvm can boot an ARM64 Image.
    private fun initialProbe(): Probe? =
        RuntimePolicy.deviceLimit(Build.VERSION.SDK_INT, machine)?.let { Probe(it) }

    private fun probe() {
        if (probeJob?.isActive == true) return
        val limit = initialProbe()
        if (limit?.capability == Capability.OLD_ANDROID) {
            log.event(current.value.runId, "probe", "skipped", mapOf("reason" to limit.capability.name))
            current.update { it.copy(probe = limit) }
            return
        }
        current.update { it.copy(probe = Probe(Capability.CHECKING)) }
        log.event(current.value.runId, "probe", "started", mapOf(
            "access" to current.value.access.name,
            "machine" to machine,
            "androidApi" to Build.VERSION.SDK_INT
        ))
        probeJob = scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { GuestAssetStore(context).hasManifest() }
                if (!found) {
                    log.event(current.value.runId, "probe", "guest manifest missing")
                    current.update { it.copy(probe = Probe(Capability.NO_IMAGE)) }
                    return@launch
                }
                val host = access.service()
                service = host
                val (answer, disk) = withContext(Dispatchers.IO) { host.probe() to host.diskCapacity(instance) }
                log.event(current.value.runId, "probe", "vm info returned", mapOf(
                    "diskGiB" to disk, "raw" to answer.take(16000)
                ))
                val detail = answer.substringAfter('\n', "")
                val result = when (val code = answer.substringBefore('\n')) {
                    "MISSING" -> Probe(Capability.NO_TOOL)
                    "NO_KVM" -> Probe(Capability.NO_VM, "未发现 /dev/kvm")
                    "DENIED" -> Probe(Capability.PERMISSION, detail)
                    "TIMEOUT" -> Probe(Capability.UNAVAILABLE, "vm info 超时")
                    else -> RuntimePolicy.parseVmInfo(code.toIntOrNull() ?: -1, detail)
                }
                val eligible = if (limit != null && (result.nonProtectedVm || result.protectedVm)) {
                    limit.copy(detail = result.detail)
                } else result
                val cpus = if (eligible.nonProtectedVm || eligible.protectedVm) {
                    withContext(Dispatchers.IO) { host.fixedCpuLimit().coerceAtLeast(1) }
                } else 1
                probedAt = SystemClock.elapsedRealtime()
                current.update {
                    val selected = if (disk > 0 && !prefs.contains("diskGiB")) disk else maxOf(disk, it.diskGiB)
                    it.copy(probe = eligible, diskCapacity = disk, diskGiB = selected,
                        fixedCpuLimit = cpus, cpuCount = configuredCpus(cpus))
                }
                log.event(current.value.runId, "probe", "completed", mapOf(
                    "capability" to eligible.capability.name,
                    "protectedVm" to eligible.protectedVm,
                    "nonProtectedVm" to eligible.nonProtectedVm,
                    "diskGiB" to disk,
                    "fixedCpuLimit" to cpus
                ))
            } catch (e: Exception) {
                if (e is CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                log.event(current.value.runId, "probe", "failed", throwable = e)
                current.update { it.copy(probe = Probe(Capability.UNAVAILABLE, e.describe())) }
            } finally {
                releaseIfIdle()
            }
        }
    }

    fun preference(mode: Preference) {
        if (current.value.busy || current.value.deleting) return
        prefs.edit { putString("mode", mode.name) }
        current.update { it.copy(preference = mode, error = null, phase = Phase.IDLE, fallback = null) }
    }

    fun memory(value: Int) {
        if (current.value.busy || value !in RuntimePolicy.memoryChoices) return
        prefs.edit { putInt("memory", value) }
        current.update { it.copy(memory = value) }
    }

    fun networkMode(mode: NetworkMode) {
        if (current.value.busy) return
        prefs.edit { putString("network", mode.name) }
        current.update { it.copy(networkMode = mode) }
    }

    fun diskSize(gib: Int) {
        val state = current.value
        if (state.busy || state.deleting || gib !in RuntimePolicy.diskChoices || gib < (state.installedGiB ?: 0)) return
        prefs.edit { putInt("diskGiB", gib) }
        current.update { it.copy(diskGiB = gib) }
    }

    fun cpu(count: Int) {
        if (current.value.busy || count !in RuntimePolicy.MATCH_HOST..current.value.fixedCpuLimit) return
        prefs.edit { putInt("cpuCount", count) }
        current.update { it.copy(cpuCount = count) }
    }

    fun enableBridge(enabled: Boolean) {
        if (enabled && !current.value.bridgeAvailable) return
        current.update { it.copy(bridgeEnabled = enabled) }
        if (!enabled) agent.cancel()
    }

    /** Start the loopback MCP endpoints for the current Linux session. The
     * Android endpoint keeps the existing consent and directory policy. */
    internal fun enableExternalMcp(enabled: Boolean) {
        if (!enabled) {
            mcpServer.stop()
            log.event(current.value.runId, "mcp", "external server stopped")
            return
        }
        val live = current.value
        if (!live.activeGuest || live.runId == 0L) return
        val linux = LinuxMcpProtocol({ current.value }, { data ->
            if (current.value.phase != Phase.ACTIVE) false
            else terminals.keys(terminal, data)
        }, { columns, rows ->
            if (current.value.phase != Phase.ACTIVE) false
            else {
                terminals.resize(terminal, columns, rows)
                true
            }
        }, { terminal })
        mcpServer.start(
            android = { bytes -> agent.protocol(live.runId).handle(byteArrayOf('J'.code.toByte()) + bytes) },
            linux = linux::handle
        )
        log.event(live.runId, "mcp", "external server started", mapOf("port" to mcpServer.state.value.port))
    }

    internal fun rotateExternalMcp(path: String) {
        mcpServer.rotate(path)
        log.event(current.value.runId, "mcp", "token rotated", mapOf("endpoint" to path))
    }

    fun addFolder(uri: Uri, flags: Int, writable: Boolean) {
        agent.cancel()
        scope.launch(Dispatchers.IO) { agent.folders.register(uri, flags, writable) }
    }

    internal fun revokeFolder(grant: FolderGrant) {
        agent.cancel()
        scope.launch(Dispatchers.IO) { agent.folders.revoke(grant) }
    }

    private suspend fun bindPreview(rule: PreviewPort): PreviewPort {
        check(current.value.previewAvailable) { "此会话不支持预览" }
        check(current.value.previews.none { it.phone == rule.phone }) { "手机端口已映射" }
        val direct = current.value.backend == Backend.PROOT ||
            "direct-network-v1" in current.value.guestCapabilities
        log.event(current.value.runId, "preview", "bind requested", mapOf(
            "phone" to rule.phone, "guest" to rule.guest, "direct" to direct
        ))
        val directRelay = if (direct) checkNotNull(directPreview) { "直连预览未就绪" } else null
        val networkRelay = if (!direct) checkNotNull(network) { "来宾网络已断开" } else null
        try {
            if (direct) directRelay!!.preview(rule) else networkRelay!!.preview(rule)
        } catch (e: java.io.IOException) {
            error("无法监听手机端口，可能已被占用")
        }
        if ((direct && directRelay !== directPreview) || (!direct && networkRelay !== network) ||
            !current.value.previewAvailable) {
            if (direct) directRelay?.stopPreview(rule.phone) else networkRelay?.stopPreview(rule.phone)
            error("会话已结束")
        }
        current.update { it.copy(previews = it.previews + rule, previewError = null) }
        log.event(current.value.runId, "preview", "bound", mapOf(
            "phone" to rule.phone, "guest" to rule.guest, "direct" to direct
        ))
        return rule
    }

    fun addPreview(phone: Int, guest: Int) {
        if (!current.value.previewAvailable) return
        scope.launch {
            try {
                bindPreview(PreviewPort(phone, guest))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                current.update { it.copy(previewError = failure.describe()) }
            }
        }
    }

    fun removePreview(phone: Int) {
        network?.stopPreview(phone)
        directPreview?.stopPreview(phone)
        log.event(current.value.runId, "preview", "removed", mapOf("phone" to phone))
        current.update { it.copy(previews = it.previews.filterNot { rule -> rule.phone == phone }, previewError = null) }
    }

    fun deleteDisk() {
        val state = current.value
        if (state.busy || state.deleting || state.disk != true ||
            state.probe.capability == Capability.CHECKING) return
        current.update { it.copy(deleting = true) }
        scope.launch {
            try {
                val host = access.service()
                withContext(Dispatchers.IO) { host.deleteDisk(instance) }
                current.update { it.copy(diskCapacity = 0, error = null) }
            } catch (e: Exception) {
                current.update { it.copy(error = "删除失败 · ${e.describe()}") }
            } finally {
                current.update { it.copy(deleting = false) }
                releaseIfIdle()
            }
        }
    }

    /** A quick VM rejection or an immediate stop must not tear down a service
     * before Android has observed its startForeground call. */
    internal fun serviceReady(id: String, cpu: CpuLock): Boolean {
        val ready = serviceStarting ?: return false
        if (!power.attach(id, cpu)) return false
        return ready.complete(Unit)
    }

    internal fun serviceRejected(id: String) {
        if (power.owns(id)) serviceStarting?.completeExceptionally(
            IllegalStateException("系统拒绝了前台服务，请检查后台运行限制后重试")
        )
    }

    internal fun serviceLost(id: String) {
        if (!power.owns(id)) return
        power.finish(id)
        stop()
    }

    internal fun awakeFor(duration: AwakeTime) {
        if (current.value.phase == Phase.STOPPING) return
        if (foreground || duration == AwakeTime.NORMAL) power.choose(duration)
    }

    fun start() {
        val state = current.value
        if (!foreground || state.busy || state.deleting) return
        val target = state.selection ?: return
        log.event(state.runId + 1, "session", "start requested", mapOf(
            "backend" to target.name,
            "preference" to state.preference.name,
            "access" to state.access.name,
            "capability" to state.probe.capability.name,
            "protectedVm" to state.probe.protectedVm,
            "nonProtectedVm" to state.probe.nonProtectedVm,
            "memoryMiB" to state.memory,
            "diskGiB" to state.diskGiB,
            "cpuCount" to state.cpuCount,
            "network" to state.networkMode.name,
            "gfxstream" to state.avfGfxstream,
            "gfxstreamEffective" to (state.avfGfxstream && target == Backend.AVF)
        ))
        userStopped = false
        reason = null
        terminals.reset()
        display.reset()
        current.update {
            it.copy(phase = Phase.PREPARING, online = false, backend = target, runId = it.runId + 1, progress = "准备环境", installPercent = null,
                error = null, fallback = null, diagnostic = "", desktopError = null, nativeDisplayActive = false,
                nativeDisplayFailed = false, ableToForceStop = false)
        }
        scope.launch {
            var problem: String? = null
            val ready = CompletableDeferred<Unit>()
            serviceStarting = ready
            val id = power.begin()
            val intent = Intent(context, SessionService::class.java)
                .putExtra(SessionService.SESSION_ID, id)
            try {
                checkNotNull(context.startForegroundService(intent)) { "无法启动前台服务" }
                checkNotNull(withTimeoutOrNull(15000) { ready.await() }) { "前台服务未就绪" }
                serviceStarting = null
                if (!userStopped) problem = runOne(target)
                if (target.isAvf && problem != null && state.preference == Preference.AUTO &&
                    !userStopped && current.value.phase in listOf(Phase.PREPARING, Phase.BOOTING)) {
                    // Never forward pending guest input to the local Android user.
                    reason = null
                    terminals.reset()
                    current.update {
                        it.copy(backend = Backend.NATIVE, phase = Phase.PREPARING, fallback = problem,
                            progress = "正在启动兼容模式", installPercent = null, runId = it.runId + 1)
                    }
                    releaseIfIdle()
                    problem = runOne(Backend.NATIVE)
                }
            } catch (e: Exception) {
                log.event(current.value.runId, "session", "start coroutine failed", throwable = e)
                problem = e.describe()
            } finally {
                serviceStarting = null
                timeout?.cancel()
                power.finish(id)
                if (ready.isCompleted) context.stopService(intent)
                val message = if (userStopped) null else reason ?: problem
                log.event(current.value.runId, "session", "finished", mapOf(
                    "backend" to target.name,
                    "cancelled" to userStopped,
                    "error" to message,
                    "phase" to current.value.phase.name
                ))
                current.update {
                    it.copy(phase = if (message == null) Phase.IDLE else Phase.FAILED, progress = "",
                        error = message, started = 0, online = false, ableToForceStop = false, installPercent = null)
                }
                display.reset()
                if (target.isAvf) probedAt = null
                if (probedAt == null && current.value.access == Access.GRANTED && foreground) probe()
                else if (target.isAvf) releaseIfIdle()
            }
        }
    }

    private suspend fun runOne(backend: Backend): String? {
        log.event(current.value.runId, "session", "backend setup", mapOf("backend" to backend.name))
        val parent = currentCoroutineContext().job
        val meter = Performance()
        display.performance = meter
        // A large JPEG must not hold up network ACKs, PTY reads, or file
        // transfers. The normal protocol only permits one outstanding frame.
        val frames = Channel<Packet>(2)
        val decoder = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.Default) {
            for (packet in frames) display.receive(packet)
        }
        val endpoint = AgentEndpoint(parent, agent.protocol(current.value.runId)) { session?.send(it) == true }
        var opened = false
        var shutdown = false
        var failure: String? = null
        return try {
            if (backend.isAvf || backend == Backend.PROOT) {
                withContext(Dispatchers.IO) {
                    GuestAssetStore(context).ensure(
                        if (backend == Backend.PROOT) GuestAssetStore.Need.PROOT else GuestAssetStore.Need.AVF
                    ) { text ->
                        current.update { it.copy(progress = text, installPercent = null) }
                    }
                }
            }
            val target = when (backend) {
                Backend.AVF -> {
                    val host = access.service()
                    service = host
                    withContext(Dispatchers.IO) { GuestSession(context, host, instance, current.value) }
                }
                Backend.PROTECTED -> {
                    val host = access.service()
                    service = host
                    withContext(Dispatchers.IO) { GuestSession(context, host, instance, current.value) }
                }
                Backend.PROOT -> ProotSession(context, current.value) { text ->
                    log.event(current.value.runId, "proot", text)
                }
                Backend.NATIVE -> withContext(Dispatchers.IO) {
                    endpoint.listen()
                    LocalSession(context, endpoint.socketName)
                }
            }
            session = target
            log.event(current.value.runId, "session", "session object created", mapOf(
                "backend" to backend.name, "guest" to target.guest
            ))
            if (userStopped) {
                closeSession()
                return null
            }
            timeout = scope.launch {
                delay(when (backend) {
                    Backend.AVF, Backend.PROTECTED, Backend.PROOT -> 300000L
                    Backend.NATIVE -> 12000L
                })
                if (current.value.phase in listOf(Phase.PREPARING, Phase.BOOTING)) {
                    reason = "启动超时，未收到环境就绪信号"
                    closeSession()
                }
            }
            terminals.run(target) { packet ->
                when (packet.type) {
                    "CAPS" -> if (target.guest && !opened) {
                        val caps = packet.text().take(512).split(' ').toSet()
                        current.update { it.copy(guestCapabilities = caps) }
                    }
                    "HELLO", "LOCAL" -> {
                        if (opened) return@run
                        if (target.guest) check(packet.type == "HELLO" && packet.text() == "debian-13 arm64 v1")
                        opened = true
                        log.event(current.value.runId, "guest", "ready", mapOf(
                            "backend" to backend.name, "hello" to packet.type,
                            "caps" to current.value.guestCapabilities.joinToString(" ")
                        ))
                        meter.ready()
                        if (target.guest) {
                            val modern = "public-v1" in current.value.guestCapabilities
                            val direct = backend == Backend.PROOT ||
                                "direct-network-v1" in current.value.guestCapabilities
                            if (direct) {
                                if (directPreview == null) directPreview = DirectPreview(parent)
                                current.update { it.copy(online = true, publicNetwork = true) }
                            } else {
                                val mode = current.value.networkMode
                                network = GuestNetwork(mode, modern, parent, target::enqueue, target::send)
                                if (mode != NetworkMode.OFFLINE) {
                                    val option = if (modern && mode == NetworkMode.INTERNET) "public" else "1"
                                    target.send(ConsoleCodec.guest("NETWORK", option.toByteArray()))
                                }
                            }
                        }
                        terminals.ready("tabs-v1" in current.value.guestCapabilities)
                        current.update {
                            if (it.phase == Phase.STOPPING) it else it.copy(
                                phase = Phase.ACTIVE, started = SystemClock.elapsedRealtime(), progress = "", installPercent = null,
                                diskCapacity = if (backend.isAvf) it.diskGiB else it.diskCapacity,
                                localShell = if (target.guest) it.localShell else packet.text()
                            )
                        }
                    }
                    "NETREADY" -> if (network != null) current.update {
                        it.copy(online = it.networkMode != NetworkMode.OFFLINE,
                            publicNetwork = it.networkMode == NetworkMode.INTERNET && packet.text() == "public")
                    }
                    "TCPOPEN", "UDPTX", "NETOPEN", "NETTX", "NETACK", "NETFIN", "NETOK", "NETDONE" -> network?.receive(packet)
                    "ACALL", "ACANCEL" -> if (target.guest && opened) endpoint.receive(packet)
                    "WARNING" -> {
                        log.event(current.value.runId, "guest-warning", packet.text())
                        current.update { it.copy(error = packet.text().take(200)) }
                    }
                    "PREP" -> if (!opened) {
                        val percent = packet.text().substringAfterLast(' ').toIntOrNull()?.takeIf { it in 0..100 }
                        if (percent != null) current.update {
                            if (it.phase != Phase.PREPARING) it
                            else it.copy(progress = "部署 Debian  ·  $percent%", installPercent = percent)
                        }
                    }
                    "WIREOK" -> if (target.guest) WireMode.parse(packet.text())?.let { meter.wire(it.display, it.files) }
                    "BOOT" -> if (!opened) current.update {
                        log.event(current.value.runId, "guest", "boot marker", mapOf("text" to packet.text()))
                        meter.booting()
                        if (it.phase == Phase.STOPPING) it else it.copy(
                            phase = Phase.BOOTING, installPercent = null,
                            progress = "等待 Debian 启动",
                            diskCapacity = if (backend.isAvf) it.diskGiB else it.diskCapacity,
                        )
                    }
                    "OUT", "TABOK", "TABOUT", "TABEND", "TABFAIL", "TABWARN" ->
                        if (opened) terminals.receive(packet)
                    "ERROR" -> {
                        log.event(current.value.runId, "guest-error", packet.text())
                        if (target.guest && session === target && current.value.activeGuest &&
                            !frames.trySend(packet).isSuccess) display.resync()
                    }
                    "JPEG", "PATCH" ->
                        if (target.guest && session === target && current.value.activeGuest &&
                            !frames.trySend(packet).isSuccess) display.resync()
                    "DESKERR" -> {
                        log.event(current.value.runId, "desktop-error", packet.text())
                        if (target.guest && opened) display.receive(packet)
                    }
                    "WINDOWS", "CLIP" ->
                        if (target.guest && opened) display.receive(packet)
                    "NATIVEREADY" -> if (target.guest) current.update {
                        it.copy(nativeDisplayActive = true, nativeDisplayFailed = false)
                    }
                    "NATIVEFAIL" -> if (target.guest) {
                        log.event(current.value.runId, "native-display", packet.text())
                        nativeDisplayFailed(packet.text().take(200))
                    }
                    "FAIL" -> {
                        failure = packet.text().take(480)
                        log.event(current.value.runId, "guest", "failure packet", mapOf("text" to packet.text()))
                    }
                    "BYE" -> {
                        shutdown = true
                        log.event(current.value.runId, "guest", "BYE")
                    }
                    "LOG" -> {
                        val text = packet.text().trim()
                        log.event(current.value.runId, "guest-log", text)
                        current.update { it.copy(diagnostic = (it.diagnostic + text + "\n").takeLast(2500)) }
                    }
                }
            }
            when {
                userStopped -> null
                reason != null -> reason
                failure != null -> failure
                !opened -> "环境未能启动，详见诊断"
                target.guest && !shutdown -> "虚拟机意外断开"
                else -> null
            }
        } catch (e: Exception) {
            log.event(current.value.runId, "session", "backend failed", mapOf("backend" to backend.name), e)
            reason ?: e.describe()
        } finally {
            timeout?.cancel()
            mcpServer.stop()
            frames.close()
            decoder.cancelAndJoin()
            agent.cancel()
            endpoint.close()
            network?.close()
            network = null
            directPreview?.close()
            directPreview = null
            current.update {
                it.copy(bridgeEnabled = false, publicNetwork = false, guestCapabilities = emptySet(),
                    nativeDisplayActive = false, nativeDisplayFailed = false,
                    previews = emptyList(), previewError = null)
            }
            exchange.reset()
            session = null
        }
    }

    fun newTerminal() {
        if (current.value.phase == Phase.ACTIVE) terminals.open()
    }

    fun selectTerminal(id: Int) {
        if (current.value.phase == Phase.ACTIVE) terminals.select(id)
    }

    fun closeTerminal(id: Int) {
        if (current.value.phase == Phase.ACTIVE) terminals.close(id)
    }

    internal fun clearTerminalWarning() = terminals.clearWarning()

    fun keys(text: String, target: TerminalHistory = terminal) {
        if (current.value.phase != Phase.ACTIVE || text.length > 65536) return
        terminals.keys(target, text.toByteArray())
    }

    fun resize(columns: Int, rows: Int, target: TerminalHistory = terminal) {
        if (current.value.phase == Phase.ACTIVE) terminals.resize(target, columns, rows)
    }

    internal fun preferGles(enabled: Boolean) {
        prefs.edit { putBoolean("preferGles", enabled) }
        current.update { it.copy(preferGles = enabled) }
    }

    internal fun avfGfxstream(enabled: Boolean) {
        if (current.value.busy || current.value.deleting) return
        prefs.edit { putBoolean("avfGfxstream", enabled) }
        current.update { it.copy(avfGfxstream = enabled) }
    }

    fun requestFrame(force: Boolean) {
        val state = current.value
        if (foreground && state.activeGuest) display.requestFrame(force, state.workstation,
            state.workstation && "watch-v1" in state.guestCapabilities)
    }

    internal suspend fun awaitNextFrame() = display.awaitNext()
    internal fun desktopHidden() = display.hidden()

    /** Attach the active AVF display service to the Android desktop surface.
     * The caller remains responsible for keeping the Surface alive. */
    internal fun attachDisplaySurface(surface: Surface): Boolean {
        val state = current.value
        val target = service ?: run {
            nativeDisplayFailed("AVF 显示服务不可用，已回退兼容桌面")
            session?.send(ConsoleCodec.guest("NATIVEOFF"))
            return false
        }
        if (state.backend != Backend.AVF || !state.avfGfxstream) {
            nativeDisplayFailed("当前会话不支持宿主 Surface，已回退兼容桌面")
            session?.send(ConsoleCodec.guest("NATIVEOFF"))
            return false
        }
        return runCatching {
            target.setDisplaySurface(surface)
            true
        }.getOrElse {
            nativeDisplayFailed("宿主 Surface 不可用，已回退兼容桌面")
            // If Xorg has already opened, make the guest abandon the native
            // profile before the regular frame loop takes over. Older guest
            // images simply ignore this optional command.
            session?.send(ConsoleCodec.guest("NATIVEOFF"))
            false
        }
    }

    internal fun clearDisplaySurface() {
        runCatching { service?.clearDisplaySurface() }
    }

    internal fun nativeDisplayFailed(message: String) {
        current.update { it.copy(nativeDisplayActive = false, nativeDisplayFailed = true, desktopError = message) }
    }

    fun desktopInput(command: String) {
        if (!foreground || !current.value.activeGuest || command.length !in 1..96) return
        val delivered = display.input("X", command)
        if (!delivered && (command.startsWith("up ") || command == "reset")) {
            val target = session
            scope.launch { target?.enqueue(ConsoleCodec.guest("X", "reset".toByteArray())) }
        }
    }

    internal fun sendDesktopText(text: String, submit: Boolean): Boolean {
        val state = current.value
        if (!foreground || !state.activeGuest || !validDesktopText(text)) return false
        if (state.workstation) return display.input(if (submit) "SUBMIT" else "TEXT", text)
        if (text.length > 128 || text.any { it.code !in 32..126 }) return false
        for (c in text) if (!display.input("X", "key " + if (c == ' ') "space" else c.toString())) return false
        return !submit || display.input("X", "key Return")
    }

    internal fun desktopMode(mode: DesktopMode) {
        if (foreground && current.value.workstation) display.view(mode)
    }

    internal fun launchApp(id: String): Boolean =
        foreground && current.value.workstation && id in desktopApplications && display.input("APP", id)

    internal fun openSharedDocument(run: Long, folder: String, file: SharedFile): DesktopViewer? {
        val state = current.value
        if (!foreground || state.runId != run || !state.desktopDocuments) return null
        val page = exchange.state.value
        if (page.working != null || page.folder != folder || file !in page.items) return null
        val viewer = DesktopViewer.forFile(file) ?: return null
        val path = runCatching { SharedFile.join(folder, file.name) }.getOrNull() ?: return null
        return viewer.takeIf { display.input("OPENFILE", "${viewer.id} ${file.bytes} $path") }
    }

    internal fun requestWindows() {
        if (foreground && current.value.workstation) display.requestWindows()
    }

    internal fun windowAction(id: Long, action: WindowAction) {
        val live = current.value
        if (action != WindowAction.FOCUS && "windows-v2" !in live.guestCapabilities) return
        if (foreground && live.workstation && windows.value.any { it.id == id }) {
            display.input(action.name, id.toString())
        }
    }

    internal suspend fun readDesktopClipboard(): String? {
        val run = current.value
        if (!foreground || !run.workstation) return null
        return display.readClipboard()?.takeIf {
            foreground && current.value.runId == run.runId && current.value.workstation
        }
    }

    internal fun clearDesktopError() = current.update { it.copy(desktopError = null) }

    fun stop() {
        val state = current.value
        if (!state.busy || state.phase == Phase.STOPPING) return
        log.event(state.runId, "session", "stop requested", mapOf("backend" to state.backend?.name))
        userStopped = true
        mcpServer.stop()
        enableBridge(false)
        network?.close()
        directPreview?.close()
        directPreview = null
        exchange.reset()
        current.update { it.copy(phase = Phase.STOPPING, progress = "正在停止", installPercent = null) }
        timeout?.cancel()
        if (state.activeGuest) {
            val stopping = session
            scope.launch { stopping?.enqueue(ConsoleCodec.guest("STOP")) }
            timeout = scope.launch {
                delay(10000)
                if (current.value.phase == Phase.STOPPING) current.update { it.copy(ableToForceStop = true) }
            }
        } else {
            closeSession()
        }
    }

    fun forceStop() {
        if (!current.value.ableToForceStop || current.value.phase != Phase.STOPPING) return
        log.event(current.value.runId, "session", "force stop requested")
        closeSession()
    }

    internal fun exportDiagnosticLog(uri: Uri): Boolean {
        val copied = log.copyTo(uri)
        log.event(current.value.runId, "diagnostic", if (copied) "log exported" else "log export failed")
        return copied
    }

    private fun closeSession() {
        mcpServer.stop()
        directPreview?.close()
        directPreview = null
        val target = session ?: return
        val remote = if (current.value.backend?.isAvf == true) service else null
        scope.launch(Dispatchers.IO) {
            runCatching { remote?.stop() }
            terminals.disconnect(target)
        }
    }

    private fun Exception.describe(): String = (message ?: javaClass.simpleName).take(480)
}
