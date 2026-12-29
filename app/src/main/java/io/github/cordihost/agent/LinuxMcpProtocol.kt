package io.github.cordihost.agent

import io.github.cordihost.BuildConfig
import io.github.cordihost.host.HostState
import io.github.cordihost.terminal.TerminalHistory
import org.json.JSONArray
import org.json.JSONObject

/** HTTP MCP facade for the active Linux session. It deliberately accepts only
 * Linux console operations and never exposes Android or Shizuku services. */
internal class LinuxMcpProtocol(
    private val state: () -> HostState,
    private val sendInput: (ByteArray) -> Boolean,
    private val resize: (Int, Int) -> Boolean,
    private val history: () -> TerminalHistory? = { null }
) {
    suspend fun handle(input: ByteArray): ByteArray {
        val body = if (input.isNotEmpty() && input[0].toInt() == 0) {
            input.copyOfRange(1, input.size)
        } else input
        val request = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return frame(error(JSONObject.NULL, -32700, "Parse error").toString())
        if (request.optString("jsonrpc") != "2.0" || request.opt("method") !is String) {
            return frame(error(request.opt("id") ?: JSONObject.NULL, -32600, "Invalid request").toString())
        }
        // MCP sends notifications such as notifications/initialized without
        // an id. They are intentionally side-effect free on this stateless
        // endpoint and need an empty accepted response over HTTP.
        if (!request.has("id")) return byteArrayOf(2)
        val id = request.opt("id") ?: JSONObject.NULL
        if (id === JSONObject.NULL || id !is String && id !is Number ||
            (id is String && id.toByteArray().size > 512)) {
            return frame(error(id, -32600, "Invalid request").toString())
        }
        val method = request.getString("method")
        val result = try { when (method) {
            "initialize" -> JSONObject().put("protocolVersion", request.optJSONObject("params")?.optString("protocolVersion") ?: "2025-11-25")
                .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                .put("serverInfo", JSONObject().put("name", "cordihost-linux").put("version", BuildConfig.VERSION_NAME))
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", JSONArray().apply {
                put(tool("linux_status", "查看当前 Linux 会话状态", emptyList()))
                    put(tool("linux_exec", "在当前 Linux PTY 中执行命令，输出回到该会话", listOf("command"), listOf("cwd")))
                put(tool("linux_pty", "向当前 Linux PTY 写入输入或调整窗口", emptyList(), listOf("input", "cols", "rows")))
                put(tool("linux_read", "读取当前 Linux PTY 输出环形缓冲区", emptyList(), listOf("cursor", "maxBytes")))
            })
            "tools/call" -> call(request.optJSONObject("params") ?: JSONObject())
            else -> return frame(error(id, -32601, "Method not found").toString())
        } } catch (failure: IllegalArgumentException) {
            return frame(error(id, -32602, failure.message ?: "Invalid arguments").toString())
        } catch (failure: IllegalStateException) {
            return frame(error(id, -32000, failure.message ?: "Linux session unavailable").toString())
        }
        return frame(JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString())
    }

    private fun call(params: JSONObject): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        val live = state()
        check(live.activeGuest && live.phase.name == "ACTIVE") { "Linux 会话尚未就绪" }
        return when (name) {
            "linux_status" -> result(status(live))
            "linux_exec" -> {
                val command = args.optString("command")
                require(command.isNotBlank() && command.length <= 32768) { "命令不能为空或过长" }
                val cwd = args.optString("cwd")
                val line = if (cwd.isBlank()) command else "cd -- ${shellQuote(cwd)} && $command"
                check(sendInput((line + "\n").toByteArray())) { "Linux PTY 已断开" }
                result(JSONObject().put("accepted", true).put("command", command))
            }
            "linux_pty" -> {
                args.optString("input").takeIf { it.isNotEmpty() }?.let {
                    require(it.length <= 32768) { "输入过长" }
                    check(sendInput(it.toByteArray())) { "Linux PTY 已断开" }
                }
                val cols = args.optInt("cols", 0)
                val rows = args.optInt("rows", 0)
                if (cols > 0 && rows > 0) check(resize(cols, rows)) { "Linux PTY 已断开" }
                result(JSONObject().put("accepted", true))
            }
            "linux_read" -> {
                val cursor = args.optString("cursor", "0").toLongOrNull() ?: 0L
                val maxBytes = args.optInt("maxBytes", 32768).coerceIn(1, 32768)
                val next = history()?.after(cursor)
                if (next == null) result(JSONObject().put("cursor", cursor).put("output", ""))
                else {
                    val count = minOf(maxBytes, next.second.size)
                    // Preserve unread bytes when a caller requests a smaller
                    // page than TerminalHistory's 32 KiB chunk.
                    val nextCursor = next.first - next.second.size + count
                    result(JSONObject().put("cursor", nextCursor).put("output",
                        String(next.second, 0, count, Charsets.UTF_8)))
                }
            }
            else -> error("Unknown tool")
        }
    }

    private fun status(live: HostState) = JSONObject().put("backend", live.backend?.name)
        .put("phase", live.phase.name).put("runId", live.runId).put("workdir", "/home/cordi")
        .put("rootScope", "Linux guest only").put("desktop", live.workstation)
        .put("network", if (live.proot || "direct-network-v1" in live.guestCapabilities)
            "DIRECT" else live.networkMode.name)

    private fun result(value: JSONObject) = JSONObject().put("isError", false)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", value.toString())))

    private fun tool(name: String, description: String, required: List<String>, optional: List<String> = emptyList()): JSONObject {
        val properties = JSONObject()
        (required + optional).forEach { key ->
            properties.put(key, JSONObject().put("type", if (key in setOf("cols", "rows", "maxBytes")) "integer" else "string"))
        }
        return JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required)).put("additionalProperties", false))
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun error(id: Any, code: Int, message: String) = JSONObject().put("jsonrpc", "2.0").put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))
    private fun frame(json: Any): ByteArray = byteArrayOf(0) + json.toString().toByteArray(Charsets.UTF_8)
}
