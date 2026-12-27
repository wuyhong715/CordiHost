package io.github.cordihost.terminal

import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import io.github.cordihost.host.NetworkMode
import io.github.cordihost.host.PreviewPort
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal data class NetworkUsage(val received: Long, val sent: Long, val dnsQueries: Long)

/** Scoped to one VM. The sockets belong to the app UID, never the Shizuku
 * service. The guest cannot select a listening interface or create a forward. */
internal class GuestNetwork(
    private val mode: NetworkMode = NetworkMode.HTTPS,
    private val modern: Boolean = false,
    parent: Job? = null,
    private val enqueue: (suspend (ByteArray) -> Boolean)? = null,
    private val send: (ByteArray) -> Boolean
) : Closeable {
    private val lifetime = SupervisorJob(parent)
    private val scope = CoroutineScope(lifetime + Dispatchers.IO)
    private val closed = AtomicBoolean()
    private val streams = ConcurrentHashMap<Int, Stream>()
    private val listeners = ConcurrentHashMap<Int, ServerSocket>()
    private val sequence = AtomicInteger()
    private val datagrams = ConcurrentHashMap<Pair<Int, NetworkAddress>, Association>()
    private val dnsSlots = Semaphore(24)
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    // Count only application socket payloads crossing the public relay. No
    // destinations or contents are recorded. A new session starts at zero.
    private val received = AtomicLong()
    private val sent = AtomicLong()
    private val dnsQueries = AtomicLong()

    fun usage() = NetworkUsage(received.get(), sent.get(), dnsQueries.get())

    fun receive(packet: Packet) {
        val body = packet.body
        if (closed.get() || body.size !in 4..(ConsoleCodec.BULK + 24)) return
        val id = ByteBuffer.wrap(body).int
        if (id == 0) return
        when (packet.type) {
            "NETOPEN", "TCPOPEN" -> {
                if (id < 0 || streams.containsKey(id)) return
                val dest: NetworkAddress?
                val domain: String?
                if (packet.type == "NETOPEN") {
                    domain = if (body.size <= 257) String(body, 4, body.size - 4, Charsets.US_ASCII) else ""
                    dest = null
                    if (mode == NetworkMode.OFFLINE || !PublicHttps.domain(domain)) {
                        reject(id)
                        return
                    }
                } else {
                    domain = null
                    val parsed = NetworkAddress.parse(body)
                    if (mode != NetworkMode.INTERNET || parsed == null || parsed.second != body.size ||
                        !(parsed.first.public || parsed.first.isDns && Build.VERSION.SDK_INT >= 29)) {
                        reject(id)
                        return
                    }
                    dest = parsed.first
                }
                if (streams.size >= MAX_TCP) {
                    reject(id)
                    return
                }
                open(Stream(id, Socket()), dest, domain)
            }
            "UDPTX" -> if (id > 0 && mode == NetworkMode.INTERNET) udp(id, body)
            "NETDONE" -> {
                streams[id]?.finished()
                if (id > 0) datagrams.forEach { (key, flow) -> if (key.first == id) flow.close() }
            }
            "NETOK" -> if (id < 0) streams[id]?.accepted?.complete(true)
            "NETTX" -> if (body.size in 5..16388) streams[id]?.offer(body)
            "NETFIN" -> streams[id]?.offer(byteArrayOf())
            "NETACK" -> streams[id]?.credit?.trySend(Unit)
        }
    }

    private fun open(stream: Stream, target: NetworkAddress?, domain: String?) {
        if (streams.putIfAbsent(stream.id, stream) != null || closed.get()) {
            streams.remove(stream.id, stream)
            stream.close()
            return
        }
        scope.launch(tcpReaders) {
            try {
                stream.run(target, domain)
            } catch (_: IOException) {
                // Propagate EOF without leaking a destination or request into the log.
            } catch (_: SecurityException) {
                // Android may refuse the underlying route.
            } finally {
                stream.close()
                streams.remove(stream.id, stream)
                write("NETDONE", stream.id)
            }
        }
    }

    private fun reject(id: Int) {
        send(ConsoleCodec.guest("NETDONE", ByteBuffer.allocate(4).putInt(id).array()))
    }

    private suspend fun write(kind: String, id: Int, data: ByteArray = byteArrayOf(), count: Int = data.size): Boolean {
        if (closed.get()) return false
        val wire = if (kind == "NETRX" || kind == "UDPRX") ConsoleCodec.chunk(kind, id, data, count)
        else ConsoleCodec.guest(kind, ByteBuffer.allocate(count + 4).putInt(id).put(data, 0, count).array())
        return enqueue?.invoke(wire) ?: send(wire)
    }

    private inner class Stream(val id: Int, val socket: Socket, val preview: PreviewPort? = null) : Closeable {
        private val done = AtomicBoolean()
        private val waiting = Channel<ByteArray>(10)
        val accepted = CompletableDeferred<Boolean>()
        private val window = if (modern) 8 else 4
        val credit = Channel<Unit>(window).apply { repeat(window) { trySend(Unit) } }

        fun offer(data: ByteArray) {
            if (!waiting.trySend(data).isSuccess) close()
        }

        fun finished() {
            accepted.complete(false)
            waiting.close()
        }

        private suspend fun reserve() = withTimeoutOrNull(120000) {
            credit.receiveCatching().getOrNull()
        } != null

        // The virtual nameserver has no real network address. Use the same
        // Android resolver as UDP, including for truncated-answer retries.
        private suspend fun dns() {
            if (!write("NETOK", id)) return
            val frames = TcpDnsFrames()
            while (!done.get()) {
                val packet = withTimeoutOrNull(30000) { waiting.receiveCatching().getOrNull() } ?: return
                if (packet.isEmpty()) {
                    if (frames.complete) write("NETFIN", id)
                    return
                }
                frames.receive(packet, 4) { question ->
                    if (!dnsSlots.tryAcquire()) throw IOException()
                    val answer = try { queryDns(question) } finally { dnsSlots.release() }
                    val response = TcpDnsFrames.reply(answer ?: throw IOException())
                    for (offset in response.indices step 16384) {
                        val fragment = response.copyOfRange(offset, minOf(offset + 16384, response.size))
                        if (!reserve() || !write("NETRX", id, fragment)) throw IOException()
                    }
                }
                if (!write("NETACK", id)) return
            }
        }

        suspend fun run(target: NetworkAddress?, domain: String?) {
            if (preview == null) {
                if (target?.isDns == true) return dns()
                val address = target ?: run {
                    val addresses = InetAddress.getAllByName(checkNotNull(domain)).filter(PublicHttps::permitted)
                    val ip = addresses.firstOrNull { it.address.size == 4 } ?: addresses.firstOrNull() ?: return
                    NetworkAddress(ip, 443)
                }
                if (done.get() || closed.get()) return
                socket.connect(InetSocketAddress(address.ip, address.port), 12000)
                if (!write("NETOK", id)) return
            } else {
                if (!write("PORTOPEN", id, ByteBuffer.allocate(2).putShort(preview.guest.toShort()).array())) return
                if (withTimeoutOrNull(12000) { accepted.await() } != true) return
            }
            socket.soTimeout = 1800000
            socket.tcpNoDelay = true
            coroutineScope {
                val writer = launch(Dispatchers.IO) {
                    var halfClosed = false
                    try {
                        val out = socket.getOutputStream()
                        for (data in waiting) {
                            if (data.isEmpty()) {
                                socket.shutdownOutput()
                                halfClosed = true
                                break
                            }
                            out.write(data, 4, data.size - 4)
                            if (preview == null) sent.addAndGet(data.size - 4L)
                            if (!write("NETACK", id)) break
                        }
                    } finally {
                        if (!halfClosed) close()
                    }
                }
                try {
                    val input = socket.getInputStream()
                    val block = ByteArray(if (modern) 16384 else 4092)
                    while (!done.get() && reserve()) {
                        val count = input.read(block)
                        if (count <= 0) {
                            if (modern && write("NETFIN", id)) withTimeoutOrNull(30000) { writer.join() }
                            break
                        }
                        if (preview == null) received.addAndGet(count.toLong())
                        if (!write("NETRX", id, block, count)) break
                    }
                } finally {
                    close()
                    writer.cancel()
                }
            }
        }

        override fun close() {
            if (!done.compareAndSet(false, true)) return
            finished()
            credit.close()
            runCatching { socket.close() }
        }
    }

    /** Caller owns the UI decision. A loopback port is reachable by other
     * applications on this phone. It is never bound to Wi-Fi or mobile data. */
    suspend fun preview(rule: PreviewPort) {
        check(!closed.get() && modern) { "来宾不支持预览" }
        val server = ServerSocket()
        try {
            // A cancelled call must not leave a bound port without a UI entry.
            withContext(Dispatchers.IO) {
                server.reuseAddress = true
                server.bind(InetSocketAddress(loopback, rule.phone), 32)
            }
            check(listeners.putIfAbsent(rule.phone, server) == null && !closed.get()) { "端口已占用" }
        } catch (failure: Exception) {
            listeners.remove(rule.phone, server)
            server.close()
            throw failure
        }
        scope.launch {
            try {
                while (isActive && !server.isClosed) {
                    val socket = server.accept()
                    if (!socket.inetAddress.isLoopbackAddress || streams.size >= MAX_TCP ||
                        listeners[rule.phone] !== server) {
                        socket.close()
                        continue
                    }
                    val id = sequence.decrementAndGet()
                    open(Stream(id, socket, rule), null, null)
                }
            } catch (_: IOException) {
                // stopPreview and session shutdown both unblock accept().
            } finally {
                listeners.remove(rule.phone, server)
                runCatching { server.close() }
            }
        }
    }

    fun stopPreview(port: Int) {
        runCatching { listeners.remove(port)?.close() }
        streams.values.filter { it.preview?.phone == port }.forEach { it.close() }
    }

    private fun udp(id: Int, bytes: ByteArray) {
        val (target, offset) = NetworkAddress.parse(bytes) ?: return
        if (bytes.size - offset !in 1..65507) return
        if (target.isDns) {
            if (bytes.size - offset !in 12..TcpDnsFrames.MAX_QUERY || !dnsSlots.tryAcquire()) return
            scope.launch {
                try {
                    val answer = queryDns(bytes.copyOfRange(offset, bytes.size))
                    if (answer != null && answer.size <= 65507 && !closed.get()) {
                        write("UDPRX", id, bytes.copyOfRange(4, offset) + answer)
                    }
                } finally {
                    dnsSlots.release()
                }
            }
        } else if (target.public) {
            val key = id to target
            val flow = datagrams[key] ?: run {
                if (datagrams.size >= MAX_UDP) return
                val fresh = Association(key, bytes.copyOf(offset))
                datagrams[key] = fresh
                scope.launch(udpReaders) {
                    try {
                        fresh.run()
                    } catch (_: IOException) {
                        // Datagram timeout or unreachable peer.
                    } catch (_: SecurityException) {
                        // The platform declined the route.
                    } finally {
                        fresh.close()
                        datagrams.remove(key, fresh)
                    }
                }
                fresh
            }
            flow.queue.trySend(bytes.copyOfRange(offset, bytes.size))
        }
    }

    private inner class Association(val key: Pair<Int, NetworkAddress>, val header: ByteArray) : Closeable {
        val queue = Channel<ByteArray>(24)
        @Volatile private var socket: DatagramSocket? = null
        private val stopped = AtomicBoolean()

        suspend fun run() = coroutineScope {
            val peer = key.second
            val client = DatagramSocket()
            socket = client
            if (stopped.get() || closed.get()) {
                client.close()
                return@coroutineScope
            }
            client.connect(InetSocketAddress(peer.ip, peer.port))
            client.soTimeout = 60000
            val writer = launch(Dispatchers.IO) {
                try {
                    for (data in queue) {
                        client.send(DatagramPacket(data, data.size))
                        sent.addAndGet(data.size.toLong())
                    }
                } finally {
                    client.close()
                }
            }
            try {
                val buf = ByteArray(65507)
                while (isActive && !stopped.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    client.receive(packet)
                    received.addAndGet(packet.length.toLong())
                    if (!closed.get()) send(ConsoleCodec.datagram(header, buf, packet.length))
                }
            } finally {
                close()
                writer.cancel()
            }
        }

        override fun close() {
            stopped.set(true)
            queue.close()
            socket?.close()
        }
    }

    private suspend fun queryDns(query: ByteArray): ByteArray? {
        if (Build.VERSION.SDK_INT < 29) return null
        dnsQueries.incrementAndGet()
        return withTimeoutOrNull(8000) { resolve(query) }
    }

    @RequiresApi(29)
    private suspend fun resolve(query: ByteArray): ByteArray? = suspendCancellableCoroutine { reply ->
        val cancellation = CancellationSignal()
        reply.invokeOnCancellation { cancellation.cancel() }
        try {
            DnsResolver.getInstance().rawQuery(null, query, DnsResolver.FLAG_EMPTY, { it.run() }, cancellation,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (reply.isActive) reply.resume(answer)
                    }
                    override fun onError(error: DnsResolver.DnsException) {
                        if (reply.isActive) reply.resume(null)
                    }
                })
        } catch (_: RuntimeException) {
            if (reply.isActive) reply.resume(null)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.keys.toList().forEach(::stopPreview)
        streams.values.toList().forEach(Stream::close)
        datagrams.values.toList().forEach(Association::close)
        lifetime.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private companion object {
        const val MAX_TCP = 96
        const val MAX_UDP = 64
        // Blocking reads cannot consume the pool used by the console writer.
        val tcpReaders = Dispatchers.IO.limitedParallelism(MAX_TCP)
        val udpReaders = Dispatchers.IO.limitedParallelism(MAX_UDP)
    }
}
