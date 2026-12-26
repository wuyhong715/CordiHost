package io.github.cordihost.terminal

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** DNS names only. Validate every resolved address and connect to that exact address. */
internal object PublicHttps {
    private val label = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

    fun domain(name: String): Boolean {
        if (name.length !in 4..253) return false
        val labels = name.split('.')
        return labels.size >= 2 && labels.all { it.matches(label) } &&
            labels.last().any(Char::isLetter) &&
            labels.last().lowercase() !in setOf("localhost", "local", "internal", "lan", "home", "onion", "arpa")
    }

    fun permitted(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val parts = ip.address.map { it.toInt() and 255 }
        val (a, b, c) = parts
        return when (parts.size) {
            4 -> a in 1..223 && a != 127 && a != 10 &&
                !(a == 100 && b in 64..127) && !(a == 169 && b == 254) &&
                !(a == 172 && b in 16..31) && !(a == 192 && (b == 168 || b == 0 || b == 88 && c == 99)) &&
                !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
            16 -> a in 32..63 && !(a == 32 && (b == 2 || b == 1 && (c == 0 || c == 13 && parts[3] == 184)))
            else -> false
        }
    }
}

/**
 * Session-scoped transport for a loopback-only guest HTTPS proxy. Runs as the
 * ordinary Android app, never as the Shizuku service. No host listening socket,
 * HTTP parsing, certificate substitution, data logging or credentials.
 */
internal class GuestNetwork(private val send: (ByteArray) -> Boolean) : Closeable {
    private val closed = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<Int, Stream>()

    fun receive(packet: Packet) {
        if (closed.get() || packet.body.size !in 4..4096) return
        val id = ByteBuffer.wrap(packet.body).int
        if (id < 1) return
        when (packet.type) {
            "NETOPEN" -> {
                val name = String(packet.body, 4, packet.body.size - 4, Charsets.US_ASCII)
                if (streams.containsKey(id)) return
                if (!PublicHttps.domain(name) || streams.size >= 8) {
                    write("NETDONE", id)
                    return
                }
                val stream = Stream(id)
                streams[id] = stream
                thread(name = "guest-https-$id", isDaemon = true) { stream.run(name) }
            }
            "NETDONE" -> streams[id]?.close()
            "NETTX" -> streams[id]?.offer(packet.body)
            "NETACK" -> streams[id]?.acknowledge()
        }
    }

    private fun write(kind: String, id: Int, data: ByteArray = byteArrayOf(), n: Int = data.size): Boolean {
        val bytes = ByteBuffer.allocate(n + 4).putInt(id).put(data, 0, n).array()
        return !closed.get() && send(ConsoleCodec.guest(kind, bytes))
    }

    override fun close() {
        closed.set(true)
        streams.values.toList().forEach(Stream::close)
    }

    private inner class Stream(private val id: Int) : Closeable {
        private val credit = Semaphore(4)
        private val waiting = ArrayBlockingQueue<ByteArray>(5)
        private val done = AtomicBoolean(false)
        private val socket = Socket()

        fun offer(bytes: ByteArray) {
            if (bytes.size <= 4 || !waiting.offer(bytes)) close()
        }

        fun acknowledge() {
            if (credit.availablePermits() < 4) credit.release()
        }

        fun run(name: String) {
            try {
                val addresses = InetAddress.getAllByName(name).filter(PublicHttps::permitted)
                val ip = addresses.firstOrNull { it.address.size == 4 } ?: addresses.firstOrNull() ?: return
                if (done.get() || closed.get()) return
                socket.connect(InetSocketAddress(ip, 443), 12000)
                socket.soTimeout = 120000
                socket.tcpNoDelay = true
                if (!write("NETOK", id)) return
                thread(name = "guest-https-out-$id", isDaemon = true) {
                    try {
                        val out = socket.getOutputStream()
                        while (!done.get()) {
                            val data = waiting.poll(120, TimeUnit.SECONDS) ?: break
                            if (data.isEmpty()) break
                            out.write(data, 4, data.size - 4)
                            if (!write("NETACK", id)) break
                        }
                    } catch (_: Exception) {
                        // The guest client sees EOF. Never copy request data to Android logs.
                    } finally {
                        close()
                    }
                }
                val input = socket.getInputStream()
                val buf = ByteArray(4092)
                while (!done.get() && credit.tryAcquire(60, TimeUnit.SECONDS)) {
                    val n = input.read(buf)
                    if (n <= 0 || !write("NETRX", id, buf, n)) break
                }
            } catch (_: Exception) {
                // DNS, connection failures and timeouts all close just this stream.
            } finally {
                close()
                streams.remove(id, this)
                write("NETDONE", id)
            }
        }

        override fun close() {
            if (!done.compareAndSet(false, true)) return
            runCatching { socket.close() }
            credit.release()
            waiting.offer(byteArrayOf())
        }
    }
}
