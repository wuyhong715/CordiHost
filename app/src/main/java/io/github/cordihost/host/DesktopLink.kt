package io.github.cordihost.host

import android.graphics.BitmapFactory
import android.os.SystemClock
import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.SharedFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray

internal enum class DesktopMode(val width: Int, val height: Int) {
    PHONE(720, 1200), PANORAMA(1440, 640), STANDARD(1024, 640), PORTRAIT(720, 1024),
    COMPACT(800, 600), WIDE(1280, 800),
    LARGE(1600, 900), FULL_HD(1920, 1080);

    val label get() = "$width × $height"
    fun matches(w: Int, h: Int) = width == w && height == h

    companion object {
        /** Use the Android window, which stays stable while an IME is shown. */
        fun automatic(widthDp: Int, heightDp: Int): DesktopMode {
            val ratio = widthDp.toFloat() / heightDp.coerceAtLeast(1)
            return when {
                ratio >= 1.9f -> PANORAMA
                ratio >= 1f -> if (widthDp >= 1050) WIDE else STANDARD
                ratio <= .53f -> PHONE
                else -> PORTRAIT
            }
        }
    }
}

internal enum class WindowAction { FOCUS, MAXIMIZE, RESTORE, MINIMIZE }

internal data class DesktopWindow(
    val id: Long, val title: String, val program: String, val active: Boolean,
    val maximized: Boolean = false, val minimized: Boolean = false
)

/** Only present a known viewer. Never auto-launch after importing a file. */
internal enum class DesktopViewer(val id: String, val label: String) {
    EDITOR("editor", "用 Mousepad 编辑"), IMAGES("images", "用 Ristretto 查看");

    companion object {
        fun forFile(file: SharedFile): DesktopViewer? {
            if (file.directory) return null
            return when (file.name.substringAfterLast('.', "").lowercase()) {
                "txt", "md", "rst", "log", "json", "py", "sh", "toml", "yaml", "yml", "ini", "csv",
                "xml", "html", "css", "js", "ts", "kt", "java", "c", "cpp", "h", "rs", "go" -> EDITOR
                "png", "jpg", "jpeg", "gif", "bmp", "tiff", "tif" -> IMAGES
                else -> null
            }
        }
    }
}

internal fun decodeWindows(source: String): List<DesktopWindow> {
    val items = JSONArray(source)
    require(items.length() <= 24)
    fun clean(text: String, max: Int) = text.filterNot { it.isISOControl() ||
        Character.getType(it) == Character.FORMAT.toInt() }.take(max).trim()
    return List(items.length()) { index ->
        val item = items.getJSONObject(index)
        val id = item.getLong("id")
        require(id in 1L..0xffffffffL)
        DesktopWindow(id, clean(item.getString("title"), 96), clean(item.getString("program"), 48),
            item.optBoolean("active"), item.optBoolean("maximized"), item.optBoolean("minimized"))
    }.distinctBy { it.id }
}

internal const val DESKTOP_TEXT_LIMIT = 8192
/** Avoid waking the emulated CPU at typing speed on a static desktop. */
internal fun frameInterval(unchanged: Int, software: Boolean): Long = when {
    unchanged >= 30 -> 320L
    unchanged >= 10 -> 145L
    software -> 78L
    else -> 50L
}
internal val desktopApplications = setOf(
    "files", "share", "editor", "images", "terminal", "software", "archive", "tasks", "calculator", "apps"
)

internal fun validDesktopText(text: String): Boolean = text.length <= DESKTOP_TEXT_LIMIT &&
    text.toByteArray().size <= DESKTOP_TEXT_LIMIT && text.none { it == '\u0000' }

internal data class PatchBounds(val mode: DesktopMode, val left: Int, val top: Int) {
    fun fits(w: Int, h: Int) = w in 1..mode.width - left && h in 1..mode.height - top

    companion object {
        fun parse(body: ByteArray): PatchBounds {
            require(body.size > 8)
            val header = ByteBuffer.wrap(body)
            fun word() = header.short.toInt() and 0xffff
            val w = word()
            val h = word()
            val mode = DesktopMode.entries.single { it.matches(w, h) }
            return PatchBounds(mode, word(), word())
        }
    }
}

/** Visible desktops grant one frame at a time. The decoder applies each
 * accepted patch in order before the next credit is issued. */
internal class DesktopLink(
    private val send: (ByteArray) -> Boolean,
    private val error: (String?) -> Unit
) {
    private val picture = MutableStateFlow<DesktopFrame?>(null)
    val image = picture.asStateFlow()
    private val clients = MutableStateFlow<List<DesktopWindow>>(emptyList())
    val windows = clients.asStateFlow()
    @Volatile var performance = Performance()
    @Volatile private var frameAt = 0L
    @Volatile private var deadline = 0L
    @Volatile private var watching = false
    private val completed = Channel<Unit>(Channel.CONFLATED)
    private var windowsAt = 0L
    private val listing = AtomicBoolean()
    @Volatile private var differential = false
    private val waiting = AtomicBoolean()
    private val needsFull = AtomicBoolean(true)
    private val unchanged = AtomicInteger()
    private val random = SecureRandom()
    private class ClipboardRead(val token: ByteArray, val result: CompletableDeferred<String?>)
    private val pending = AtomicReference<ClipboardRead?>()

    fun cancelClipboard() {
        pending.getAndSet(null)?.result?.complete(null)
    }

    @Synchronized fun reset() {
        cancelClipboard()
        watching = false
        completed.trySend(Unit)
        picture.value = null
        clients.value = emptyList()
        listing.set(false)
        waiting.set(false)
        unchanged.set(0)
        needsFull.set(true)
    }

    fun interval(software: Boolean): Long = frameInterval(unchanged.get(), software)

    /** The launcher and the window sheet can poll at the same time. Keep at
     * most one unanswered X11 query in the guest's input queue. */
    fun requestWindows(now: Long = SystemClock.elapsedRealtime()) {
        if (listing.get() && now - windowsAt < 10000L) return
        windowsAt = now
        listing.set(true)
        if (!input("WINDOWS")) listing.set(false)
    }

    /** Wait for damage or a bounded heartbeat. Never poll a busy decoder.
     * A missed frame is recovered as a full image after the watchdog. */
    suspend fun awaitNext(software: Boolean) {
        if (!watching) {
            delay(interval(software))
            return
        }
        val issued = frameAt
        while (waiting.get()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0 || withTimeoutOrNull(remaining) { completed.receive() } == null) break
        }
        val minimum = watchInterval(software, performance.graphics.value)
        delay((issued + minimum - SystemClock.elapsedRealtime()).coerceAtLeast(1))
    }

    fun hidden() {
        performance.hidden()
        if (watching && waiting.get()) send(ConsoleCodec.guest("UNWATCH"))
    }

    @Synchronized fun requestFrame(
        force: Boolean, modern: Boolean, watch: Boolean = false, now: Long = SystemClock.elapsedRealtime()
    ) {
        differential = modern
        watching = watch
        if (force) {
            needsFull.set(true)
            unchanged.set(0)
        }
        if (waiting.get() && now < deadline) {
            if (force && watch) send(ConsoleCodec.guest("UNWATCH"))
            return
        }
        if (waiting.getAndSet(true)) needsFull.set(true)
        frameAt = now
        // A cold Xvfb + window manager can take tens of seconds on TCG.
        // Don't queue duplicate, full-resolution captures during startup.
        deadline = now + if (watch && picture.value == null) 60000L else 12000L
        val option = when {
            needsFull.getAndSet(false) || picture.value == null -> "force"
            watch -> "watch"
            modern -> "diff"
            else -> ""
        }
        if (!send(ConsoleCodec.guest("FRAME", option.toByteArray()))) {
            waiting.set(false)
            needsFull.set(true)
        } else performance.requested()
    }

    fun input(kind: String, arg: String = ""): Boolean {
        val sent = send(ConsoleCodec.guest(kind, arg.toByteArray()))
        if (!sent && !arg.startsWith("move ")) error("桌面通道繁忙，请重试")
        if (sent && (kind == "TEXT" || kind == "SUBMIT" ||
                kind == "X" && arg != "reset" && !arg.startsWith("move "))) performance.input()
        // If polling has slowed down, enqueue a fresh sample behind the
        // first user input. Subsequent moves still share one in-flight frame.
        if (!watching && sent && kind != "WINDOWS" && arg != "reset" && kind != "VIEW" &&
            unchanged.getAndSet(0) >= 10 && picture.value != null) {
            requestFrame(force = false, modern = differential)
        }
        return sent
    }

    fun view(mode: DesktopMode) {
        if (input("VIEW", "${mode.width} ${mode.height}")) needsFull.set(true)
    }

    suspend fun readClipboard(): String? {
        val request = ClipboardRead(ByteArray(8).also(random::nextBytes), CompletableDeferred())
        if (!pending.compareAndSet(null, request)) return null
        return try {
            if (!send(ConsoleCodec.guest("CLIPREAD", request.token))) return null
            withTimeoutOrNull(8500) { request.result.await() }
        } finally {
            pending.compareAndSet(request, null)
        }
    }

    fun receive(packet: Packet) {
        val body = packet.body
        when (packet.type) {
            "CLIP" -> {
                val request = pending.get() ?: return
                if (body.size !in 8..8 + DESKTOP_TEXT_LIMIT ||
                    !body.copyOfRange(0, 8).contentEquals(request.token)) return
                val text = runCatching { body.decodeToString(8, body.size, throwOnInvalidSequence = true) }.getOrNull()
                if (pending.compareAndSet(request, null)) request.result.complete(text?.takeIf(::validDesktopText))
            }
            "WINDOWS" -> {
                clients.value = runCatching { decodeWindows(packet.text()) }.getOrElse { emptyList() }
                listing.set(false)
            }
            "DESKERR" -> {
                cancelClipboard()
                error(packet.text().take(160))
            }
            "ERROR", "JPEG", "PATCH" -> try {
                if (packet.type == "ERROR") {
                    needsFull.set(true)
                    error(packet.text().take(160))
                } else if (body.isNotEmpty()) {
                    val started = System.nanoTime()
                    val patch = packet.type == "PATCH"
                    val result = decode(body, patch, started)
                    performance.decoded(body.size, System.nanoTime() - started, patch,
                        result.copiedPixels, result.width * result.height)
                    picture.value = result
                    unchanged.set(0)
                    if (packet.type == "JPEG") error(null)
                } else {
                    unchanged.incrementAndGet()
                    performance.idle()
                }
            } catch (_: Exception) {
                needsFull.set(true)
                error("画面不完整，正在请求完整帧")
            } finally {
                waiting.set(false)
                completed.trySend(Unit)
            }
        }
    }

    fun resync() {
        needsFull.set(true)
    }

    private fun decode(data: ByteArray, patch: Boolean, started: Long): DesktopFrame {
        val bounds = if (patch) PatchBounds.parse(data) else null
        val offset = if (patch) 8 else 0
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, offset, data.size - offset, options)
        require(options.outMimeType == "image/jpeg" || (patch && options.outMimeType == "image/png"))
        val previous = picture.value
        if (bounds == null) {
            require(DesktopMode.entries.any { it.matches(options.outWidth, options.outHeight) })
        } else {
            require(previous != null && bounds.mode.matches(previous.width, previous.height))
            require(bounds.fits(options.outWidth, options.outHeight))
        }
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(data, offset, data.size - offset))
        if (bounds == null) return DesktopFrame.full(decoded, started)
        if (performance.graphics.value.active) {
            return requireNotNull(previous).append(bounds.left, bounds.top, decoded, started)
        }
        return try {
            requireNotNull(previous).patch(bounds.left, bounds.top, decoded, started)
        } finally {
            decoded.recycle()
        }
    }
}
