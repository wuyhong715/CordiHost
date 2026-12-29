package io.github.cordihost.terminal

import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class TerminalTabsState(
    val items: List<Int> = emptyList(),
    val selectedId: Int? = null,
    val history: TerminalHistory = TerminalHistory(1),
    val supported: Boolean = false,
    val opening: Boolean = false,
    val closing: Int? = null,
    val unread: Set<Int> = emptySet(),
    val warning: String? = null
) {
    val canOpen: Boolean get() = supported && !opening && closing == null && items.size < 8
}

/** One workspace owns the terminal list. The VM has a shared wire with tagged
 * PTYs, while the local backend has one independent native process per tab.
 * A closing PTY must never destroy another terminal or the desktop. */
internal class TerminalTabs {
    private class Tab(val channel: Session, val history: TerminalHistory = TerminalHistory()) {
        var dimensions: Pair<Int, Int>? = null
    }

    private class Run(val source: Session, val scope: CoroutineScope) {
        val tabs = linkedMapOf<Int, Tab>()
        val empty = CompletableDeferred<Unit>()
        var pendingId: Int? = null
        var starting: Session? = null
        var sequence = 1
        var started = false
        var stopped = false
    }

    private val state = MutableStateFlow(TerminalTabsState())
    val view = state.asStateFlow()
    private var owner: Run? = null
    private var size = 80 to 24

    @Synchronized fun reset() {
        check(owner == null)
        state.value = TerminalTabsState()
    }

    suspend fun run(source: Session, consume: (Packet) -> Unit): Unit = coroutineScope {
        val run = Run(source, this)
        synchronized(this@TerminalTabs) {
            check(owner == null)
            owner = run
        }
        try {
            try {
                source.run(consume)
            } catch (failure: IOException) {
                // Closing a local PTY can interrupt its blocking read.
                if (source.guest || !run.started) throw failure
            }
            if (!source.guest) {
                synchronized(this@TerminalTabs) { end(run, 1) }
                run.empty.await()
            }
        } finally {
            disconnect(source)
            synchronized(this@TerminalTabs) {
                owner = null
                // Allow the last screen to be read after stopping a workspace.
                state.value = TerminalTabsState(history = state.value.history)
            }
        }
    }

    /** Called on the IO dispatcher when the workspace is being stopped. */
    fun disconnect(source: Session) {
        val peers = synchronized(this) {
            val run = owner?.takeIf { it.source === source && !it.stopped }
            if (run == null) emptySet() else {
                run.stopped = true
                run.empty.complete(Unit)
                run.tabs.values.map { it.channel }.toSet() + listOfNotNull(run.starting)
            }
        }
        for (peer in peers) peer.close()
        source.close()
    }

    @Synchronized fun ready(multi: Boolean) {
        val run = owner ?: return
        if (run.started || run.stopped) return
        run.started = true
        state.value = TerminalTabsState(supported = multi || !run.source.guest)
        add(run, 1, run.source)
    }

    private fun add(run: Run, id: Int, channel: Session) {
        if (run.stopped) return
        run.starting = null
        run.pendingId = null
        run.tabs[id] = Tab(channel)
        state.value = state.value.copy(items = run.tabs.keys.toList(), opening = false)
        select(id)
    }

    @Synchronized fun select(id: Int) {
        val run = owner ?: return
        val tab = run.tabs[id] ?: return
        val old = state.value
        if (run.stopped || old.opening || old.closing == id) return
        state.value = old.copy(selectedId = id, history = tab.history, unread = old.unread - id, warning = null)
        sendSize(id, tab)
    }

    @Synchronized fun open() {
        val run = owner ?: return
        if (run.stopped || !state.value.canOpen || run.sequence == Int.MAX_VALUE) return
        val id = ++run.sequence
        run.pendingId = id
        state.value = state.value.copy(opening = true, warning = null)
        if (run.source.guest) {
            if (!run.source.send(tagged("TABOPEN", id))) failed(run, id)
        } else {
            run.scope.launch(Dispatchers.IO) { runLocal(run, id) }
        }
    }

    private suspend fun runLocal(run: Run, id: Int) {
        var peer: Session? = null
        try {
            val channel = run.source.anotherLocalPty()
            peer = channel
            synchronized(this) {
                if (run.stopped || run.pendingId != id) return
                run.starting = channel
            }
            channel.run { packet ->
                synchronized(this) {
                    if (run.stopped) return@synchronized
                    if (packet.type == "LOCAL" && run.pendingId == id) add(run, id, channel)
                    if (packet.type == "OUT") append(run, id, packet.body)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Isolate a failed process or a broken pipe to its own tab.
        } finally {
            peer?.close()
            synchronized(this) {
                if (run.pendingId == id) failed(run, id) else end(run, id)
            }
        }
    }

    @Synchronized fun close(id: Int) {
        val run = owner ?: return
        val tab = run.tabs[id] ?: return
        val stateNow = state.value
        if (run.stopped || !stateNow.supported || stateNow.opening || stateNow.closing != null) return
        state.value = stateNow.copy(closing = id, warning = null)
        if (run.source.guest) {
            if (!run.source.send(tagged("TABCLOSE", id))) {
                state.value = stateNow.copy(warning = "终端繁忙，请稍后再关闭")
            }
        } else {
            run.scope.launch(Dispatchers.IO) { tab.channel.close() }
        }
    }

    @Synchronized fun receive(packet: Packet) {
        val run = owner ?: return
        if (run.stopped) return
        val data = packet.body
        if (packet.type == "OUT") {
            append(run, 1, data)
            return
        }
        if (!run.source.guest || !state.value.supported || data.size < 4) return
        val id = ByteBuffer.wrap(data).int
        if (packet.type == "TABOUT") {
            if (id > 1 && data.size in 5..4100) append(run, id, data, skip = 4)
        } else if (data.size == 4) {
            when (packet.type) {
                "TABOK" -> if (run.pendingId == id) add(run, id, run.source)
                "TABFAIL" -> failed(run, id)
                "TABEND" -> end(run, id)
                "TABWARN" -> if (id in run.tabs) warn(id)
            }
        }
    }

    private fun append(run: Run, id: Int, bytes: ByteArray, skip: Int = 0) {
        val tab = run.tabs[id] ?: return
        tab.history.append(bytes, skip)
        val old = state.value
        if (id != old.selectedId && id !in old.unread) state.value = old.copy(unread = old.unread + id)
    }

    private fun failed(run: Run, id: Int) {
        if (run.stopped || run.pendingId != id) return
        run.pendingId = null
        run.starting = null
        state.value = state.value.copy(opening = false, warning = "无法新建终端，请稍后重试")
        finishIfEmpty(run)
    }

    private fun end(run: Run, id: Int) {
        if (run.stopped || run.tabs.remove(id) == null) return
        val old = state.value
        val items = run.tabs.keys.toList()
        val selected = if (old.selectedId != id) old.selectedId
            else items.getOrNull(old.items.indexOf(id)) ?: items.lastOrNull()
        val tab = selected?.let { run.tabs[it] }
        state.value = old.copy(items = items, selectedId = selected, history = tab?.history ?: old.history,
            unread = old.unread - id - listOfNotNull(selected), closing = old.closing?.takeUnless { it == id })
        if (selected != null && selected != old.selectedId && tab != null) sendSize(selected, tab)
        finishIfEmpty(run)
    }

    private fun finishIfEmpty(run: Run) {
        if (!run.source.guest && run.tabs.isEmpty() && run.pendingId == null) {
            run.stopped = true
            run.empty.complete(Unit)
        }
    }

    // History identity is also the view's input token. Late IME, paste and
    // resize events from a released WebView cannot address a different shell.
    @Synchronized fun keys(history: TerminalHistory, bytes: ByteArray): Boolean {
        val run = owner ?: return false
        val current = state.value
        val id = current.selectedId ?: return false
        val tab = run.tabs[id] ?: return false
        if (run.stopped || tab.history !== history || current.closing == id || current.opening) return false
        if (!tab.channel.guest || id == 1) {
            if (!tab.channel.keys(bytes)) {
                warn(id)
                return false
            }
            return true
        }
        val limit = ConsoleCodec.MAX_CHUNK - 4
        for (offset in bytes.indices step limit) {
            val part = bytes.copyOfRange(offset, minOf(offset + limit, bytes.size))
            if (!tab.channel.send(tagged("TABIN", id, part))) {
                warn(id)
                return false
            }
        }
        return true
    }

    @Synchronized fun resize(history: TerminalHistory, columns: Int, rows: Int) {
        val run = owner ?: return
        val id = state.value.selectedId ?: return
        val tab = run.tabs[id] ?: return
        if (run.stopped || tab.history !== history) return
        size = columns.coerceIn(1, 512) to rows.coerceIn(1, 256)
        // xterm reports size on initial fit, resize and IME layout.
        // Selecting a tab still explicitly reasserts its PTY dimensions.
        if (tab.dimensions != size) sendSize(id, tab)
    }

    private fun sendSize(id: Int, tab: Tab) {
        val (cols, rows) = size
        val frame = if (tab.channel.guest && id != 1) {
            tagged("TABSIZE", id, "$cols $rows".toByteArray())
        } else ConsoleCodec.size(tab.channel.guest, cols, rows)
        if (tab.channel.send(frame)) tab.dimensions = size
    }

    private fun warn(id: Int) {
        state.value = state.value.copy(warning = "终端 $id 繁忙，部分输入未发送")
    }

    @Synchronized fun clearWarning() {
        state.value = state.value.copy(warning = null)
    }

    private fun tagged(kind: String, id: Int, content: ByteArray = byteArrayOf()) =
        ConsoleCodec.guest(kind, ByteBuffer.allocate(4 + content.size).putInt(id).put(content).array())
}
