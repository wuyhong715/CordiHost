package io.github.cordihost.terminal

import io.github.cordihost.host.PreviewPort
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Loopback TCP forwarding for PRoot, which shares the app network namespace. */
internal class DirectPreview(parent: Job? = null) : Closeable {
    private val lifetime = SupervisorJob(parent)
    private val scope = CoroutineScope(lifetime + Dispatchers.IO)
    private val listeners = ConcurrentHashMap<Int, ServerSocket>()
    private val relays = ConcurrentHashMap.newKeySet<Socket>()
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val closed = AtomicBoolean()

    suspend fun preview(rule: PreviewPort) {
        check(!closed.get()) { "预览已关闭" }
        val server = withContext(Dispatchers.IO) {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopback, rule.phone), 32)
            }
        }
        check(listeners.putIfAbsent(rule.phone, server) == null) {
            server.close()
            "端口已占用"
        }
        scope.launch {
            try {
                while (isActive && !server.isClosed) {
                    val client = server.accept()
                    if (!client.inetAddress.isLoopbackAddress || listeners[rule.phone] !== server) {
                        client.close()
                    } else {
                        scope.launch { relay(client, rule.guest) }
                    }
                }
            } catch (_: Exception) {
                // Closing the listener is the normal shutdown path.
            } finally {
                listeners.remove(rule.phone, server)
                runCatching { server.close() }
            }
        }
    }

    fun stopPreview(phone: Int) {
        runCatching { listeners.remove(phone)?.close() }
    }

    private suspend fun relay(client: Socket, guest: Int) {
        relays.add(client)
        val peer = Socket()
        relays.add(peer)
        try {
            withContext(Dispatchers.IO) { peer.connect(InetSocketAddress(loopback, guest), 5000) }
            kotlinx.coroutines.coroutineScope {
                val a = launch(Dispatchers.IO) { client.getInputStream().copyTo(peer.getOutputStream()) }
                val b = launch(Dispatchers.IO) { peer.getInputStream().copyTo(client.getOutputStream()) }
                joinAll(a, b)
            }
        } catch (_: Exception) {
            // Client or guest service closed the connection.
        } finally {
            relays.remove(client)
            relays.remove(peer)
            runCatching { client.close() }
            runCatching { peer.close() }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.values.forEach { runCatching { it.close() } }
        relays.forEach { runCatching { it.close() } }
        lifetime.cancel()
    }
}
