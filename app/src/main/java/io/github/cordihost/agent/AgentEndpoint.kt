package io.github.cordihost.agent

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.Packet
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*

/** One endpoint per terminal. Native clients must have the app UID. A VM
 * receives only its own request/reply frames through its console. */
internal class AgentEndpoint(
    parent: Job,
    private val protocol: AgentProtocol,
    private val send: (ByteArray) -> Boolean
) : Closeable {
    val socketName = "io.github.cordihost." + UUID.randomUUID().toString()
    private val lifetime = SupervisorJob(parent)
    private val scope = CoroutineScope(lifetime + Dispatchers.IO)
    private var server: LocalServerSocket? = null
    private val active = ConcurrentHashMap<Int, Job>()
    private val clients = ConcurrentHashMap.newKeySet<LocalSocket>()

    fun listen() {
        val listener = LocalServerSocket(socketName)
        server = listener
        scope.launch {
            try {
                while (isActive) {
                    val client = listener.accept()
                    val sameUid = runCatching { client.peerCredentials.uid == Process.myUid() }.getOrDefault(false)
                    if (!sameUid || clients.size >= 8 || !isActive) {
                        client.close()
                        continue
                    }
                    clients.add(client)
                    launch clientTask@{
                        try {
                            client.soTimeout = 15000
                            val input = DataInputStream(client.inputStream)
                            val length = input.readInt()
                            if (length !in 1..ConsoleCodec.BULK) return@clientTask
                            val request = ByteArray(length)
                            input.readFully(request)
                            // The native client makes exactly one request per
                            // connection. A closed client (for example Ctrl+C)
                            // must also dismiss pending prompts and stop copies.
                            val owner = currentCoroutineContext().job
                            val watch = launch {
                                val peer = arrayOf(StructPollfd().apply {
                                    fd = client.fileDescriptor
                                    events = OsConstants.POLLIN.toShort()
                                })
                                while (isActive) {
                                    delay(250)
                                    if (runCatching { Os.poll(peer, 0) }.getOrDefault(0) > 0) {
                                        owner.cancel()
                                        break
                                    }
                                }
                            }
                            val reply = try { protocol.handle(request) } finally { watch.cancel() }
                            val output = DataOutputStream(client.outputStream)
                            output.writeInt(reply.size)
                            output.write(reply)
                            output.flush()
                        } catch (_: IOException) {
                            // Client closed or its bounded request timed out.
                        } finally {
                            clients.remove(client)
                            runCatching { client.close() }
                        }
                    }
                }
            } catch (_: IOException) {
                // Closing the session interrupts accept().
            }
        }
    }

    fun receive(packet: Packet) {
        if (!lifetime.isActive || packet.body.size !in 4..(ConsoleCodec.BULK + 4)) return
        val id = ByteBuffer.wrap(packet.body).int
        if (id <= 0) return
        if (packet.type == "ACANCEL") {
            active[id]?.cancel()
            return
        }
        if (active.size >= 8 || active.containsKey(id)) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = protocol.handle(packet.body.copyOfRange(4, packet.body.size))
            val response = ByteBuffer.allocate(4 + result.size).putInt(id).put(result).array()
            val wire = ConsoleCodec.guest("AREPLY", response)
            while (isActive && !send(wire)) delay(25)
        }
        active[id] = job
        job.invokeOnCompletion { active.remove(id, job) }
        job.start()
    }

    override fun close() {
        lifetime.cancel()
        server?.let {
            runCatching { Os.shutdown(it.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { it.close() }
        }
        clients.toList().forEach { runCatching { it.close() } }
        server = null
    }
}
