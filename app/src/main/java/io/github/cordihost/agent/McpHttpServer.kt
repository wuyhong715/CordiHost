package io.github.cordihost.agent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A small loopback-only Streamable HTTP transport for the two CordiHost MCPs.
 * The protocol implementation remains shared with the existing stdio/socket
 * transport. One request is served per connection and clients are expected to
 * reuse the endpoint URL. */
internal class McpHttpServer(private val context: Context? = null) {
    data class Endpoint(
        val path: String,
        val url: String,
        val token: String
    )

    data class State(
        val running: Boolean = false,
        val port: Int = 0,
        val android: Endpoint? = null,
        val linux: Endpoint? = null
    )

    private val random = SecureRandom()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var server: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private var androidHandler: (suspend (ByteArray) -> ByteArray)? = null
    private var linuxHandler: (suspend (ByteArray) -> ByteArray)? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    @Synchronized
    fun start(
        android: suspend (ByteArray) -> ByteArray,
        linux: suspend (ByteArray) -> ByteArray
    ): State {
        stop()
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        }
        val port = socket.localPort
        val base = "http://127.0.0.1:$port"
        // A session gets fresh credentials even if Android retained an older
        // encrypted token. This makes a stopped session impossible to resume
        // with a copied URL when the user enables MCP again later.
        val androidEndpoint = Endpoint("/mcp/android", "$base/mcp/android", token("android", force = true))
        val linuxEndpoint = Endpoint("/mcp/linux", "$base/mcp/linux", token("linux", force = true))
        server = socket
        androidHandler = android
        linuxHandler = linux
        val worker = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = worker
        _state.value = State(true, port, androidEndpoint, linuxEndpoint)
        acceptJob = worker.launch {
            try {
                while (true) {
                    val client = socket.accept()
                    launch { handle(client) }
                }
            } catch (_: java.io.IOException) {
                // Closing the server socket is the normal shutdown path.
            }
        }
        return _state.value
    }

    @Synchronized
    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
        runCatching { server?.close() }
        server = null
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        androidHandler = null
        linuxHandler = null
        _state.value = State()
    }

    @Synchronized
    fun rotate(path: String): State {
        val old = _state.value
        if (!old.running) return old
        val endpoint = when (path) {
            "/mcp/android" -> old.android?.copy(token = token("android", force = true))
            "/mcp/linux" -> old.linux?.copy(token = token("linux", force = true))
            else -> return old
        }
        val next = if (path == "/mcp/android") old.copy(android = endpoint) else old.copy(linux = endpoint)
        _state.value = next
        return next
    }

    private suspend fun handle(socket: Socket) {
        clients.add(socket)
        try {
            socket.use { client ->
                runCatching {
                    client.soTimeout = 15_000
                    val input = BufferedInputStream(client.getInputStream())
                    val request = readRequest(input) ?: return@runCatching
                    val live = _state.value
                    val android = live.android
                    val linux = live.linux
                    if (!live.running || android == null || linux == null) return@runCatching
                    val target = when (request.path) {
                        android.path -> if (request.auth == android.token) androidHandler else null
                        linux.path -> if (request.auth == linux.token) linuxHandler else null
                        else -> null
                    }
                    val response = when {
                        request.method != "POST" -> http(405, "Method Not Allowed", "")
                        request.path != android.path && request.path != linux.path -> http(404, "Not Found", "")
                        request.auth == null -> http(401, "Unauthorized", "")
                        target == null -> http(401, "Unauthorized", "")
                        request.contentType?.lowercase()?.startsWith("application/json") != true ->
                            http(415, "Unsupported Media Type", "")
                        else -> {
                            val currentToken = when (request.path) {
                                android.path -> _state.value.android?.token
                                linux.path -> _state.value.linux?.token
                                else -> null
                            }
                            if (!_state.value.running || currentToken != request.auth) {
                                http(401, "Unauthorized", "")
                            } else {
                                val frame = target(request.body)
                                when (frame.firstOrNull()?.toInt()) {
                                    2 -> http(202, "Accepted", "")
                                    1 -> http(400, "Bad Request", jsonError(String(frame.copyOfRange(1, frame.size))))
                                    else -> http(200, "OK", String(frame.copyOfRange(1, frame.size)))
                                }
                            }
                        }
                    }
                    BufferedOutputStream(client.getOutputStream()).use { output ->
                        output.write(response.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                }
            }
        } finally {
            clients.remove(socket)
        }
    }

    private data class Request(
        val method: String,
        val path: String,
        val auth: String?,
        val contentType: String?,
        val body: ByteArray
    )

    private fun readRequest(input: BufferedInputStream): Request? {
        val first = readLine(input, 8192) ?: return null
        val parts = first.split(' ', limit = 3)
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = readLine(input, 8192) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            if (headers.size > 64) return null
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..MAX_BODY) return null
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count <= 0) return null
            offset += count
        }
        val authorization = headers["authorization"]?.let {
            if (it.regionMatches(0, "Bearer ", 0, 7, ignoreCase = true)) it.substring(7).trim() else null
        }
        return Request(parts[0], parts[1].substringBefore('?'), authorization, headers["content-type"], body)
    }

    private fun readLine(input: BufferedInputStream, limit: Int): String? {
        val bytes = ByteArray(limit)
        var size = 0
        while (size < limit) {
            val value = input.read()
            if (value < 0) return if (size == 0) null else String(bytes, 0, size, Charsets.ISO_8859_1)
            if (value == '\n'.code) {
                if (size > 0 && bytes[size - 1] == '\r'.code.toByte()) size--
                return String(bytes, 0, size, Charsets.ISO_8859_1)
            }
            bytes[size++] = value.toByte()
        }
        return null
    }

    private fun http(code: Int, reason: String, body: String): String {
        val bytes = body.toByteArray(Charsets.UTF_8)
        return buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
            append(body)
        }
    }

    private fun jsonError(message: String) = runCatching {
        val parsed = JSONObject(message)
        parsed.toString()
    }.getOrElse {
        JSONObject().put("jsonrpc", "2.0").put("error", JSONObject().put("code", -32000).put("message", "请求失败")).toString()
    }

    private fun token(name: String, force: Boolean = false): String {
        if (!force) loadToken(name)?.let { return it }
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).also { saveToken(name, it) }
    }

    private fun loadToken(name: String): String? = runCatching {
        val prefs = context?.getSharedPreferences("mcp_tokens", Context.MODE_PRIVATE) ?: return null
        val encoded = prefs.getString(name, null) ?: return null
        val parts = encoded.split('.', limit = 2)
        if (parts.size != 2) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.getUrlDecoder().decode(parts[0])))
        String(cipher.doFinal(Base64.getUrlDecoder().decode(parts[1])), Charsets.UTF_8)
    }.getOrNull()

    private fun saveToken(name: String, token: String) {
        runCatching {
            val context = context ?: return
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.iv)
            val encrypted = Base64.getUrlEncoder().withoutPadding().encodeToString(
                cipher.doFinal(token.toByteArray(Charsets.UTF_8)))
            context.getSharedPreferences("mcp_tokens", Context.MODE_PRIVATE).edit()
                .putString(name, "$iv.$encrypted").apply()
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return generator.generateKey()
    }

    private companion object {
        const val MAX_BODY = 1024 * 1024
        const val KEY_ALIAS = "cordihost-mcp-token"
    }
}
