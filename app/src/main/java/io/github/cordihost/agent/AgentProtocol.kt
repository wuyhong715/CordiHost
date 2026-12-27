package io.github.cordihost.agent

import io.github.cordihost.terminal.ConsoleCodec
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Both the native command and MCP stdio call this closed set of tools.
 * The first byte is a transport tag, never part of the JSON-RPC document. */
internal class AgentProtocol(
    private val perform: suspend (String, Map<String, String>) -> JSONObject
) {
    private data class Tool(
        val command: String, val help: String, val required: List<String> = emptyList(),
        val optional: List<String> = emptyList()
    ) {
        val name get() = "android_$command"
        val keys get() = required + optional

        fun definition(): JSONObject {
            val props = JSONObject()
            for (key in keys) {
                props.put(key, if (key == "port") {
                    JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 65535)
                } else {
                    JSONObject().put("type", "string").put("description", descriptions[key] ?: key)
                })
            }
            return JSONObject().put("name", name).put("description", help)
                .put("inputSchema", JSONObject().put("type", "object").put("properties", props)
                    .put("additionalProperties", false).put("required", JSONArray(required)))
        }

        fun arguments(params: JSONObject): Map<String, String> {
            require(params.keys().asSequence().all { it in keys })
            require(required.all { params.has(it) })
            return keys.filter(params::has).associateWith { key ->
                val value = params.get(key)
                if (key == "port") {
                    require(value is Int && value in 1..65535)
                    value.toString()
                } else {
                    require(value is String && '\u0000' !in value)
                    value
                }
            }
        }
    }

    suspend fun handle(input: ByteArray): ByteArray {
        if (input.size !in 1..ConsoleCodec.BULK) return frame(1, "请求过大")
        val body = String(input, 1, input.size - 1, Charsets.UTF_8)
        return when (input.first().toInt().toChar()) {
            'C' -> cli(body)
            'J' -> mcp(body)
            else -> frame(1, "未知调用方式")
        }
    }

    private suspend fun cli(body: String): ByteArray {
        val args = body.split('\u0000')
        if (args.first() in listOf("", "help", "-h", "--help")) {
            return frame(0, "CordiHost • ~/Share ↔ Android\n" + tools.joinToString("\n") {
                "cordi " + (listOf(it.command) + it.required.map { key -> "<$key>" } +
                    it.optional.map { key -> "[$key]" }).joinToString(" ") + "\n  " + it.help
            } + "\ncordi mcp\n  启动 MCP stdio 服务")
        }
        val tool = tools.find { it.command == args.first() } ?: return frame(1, "未知命令，请运行 cordi help")
        if (args.size - 1 !in tool.required.size..tool.keys.size) return frame(1, "参数不完整或多余，请运行 cordi help")
        return try {
            val response = perform(tool.command, tool.keys.zip(args.drop(1)).toMap())
            val text = if (tool.command == "read") response.getString("text") else response.toString(2)
            frame(0, text)
        } catch (failure: Exception) {
            frame(1, describe(failure))
        }
    }

    private suspend fun mcp(text: String): ByteArray {
        val request = try { JSONObject(text) } catch (_: Exception) {
            return rpcError(JSONObject.NULL, -32700, "Parse error")
        }
        val id = request.opt("id") ?: JSONObject.NULL
        if (request.optString("jsonrpc") != "2.0" || request.opt("method") !is String ||
            !(id === JSONObject.NULL || id is String || id is Number) ||
            (id is String && id.toByteArray().size > 512)) {
            return rpcError(JSONObject.NULL, -32600, "Invalid request")
        }
        // Notifications have no response and must never dispatch a tool.
        if (!request.has("id")) return frame(2, "")
        val params = request.optJSONObject("params") ?: JSONObject()
        val result = when (request.getString("method")) {
            "initialize" -> {
                val version = params.optString("protocolVersion").takeIf { it in versions } ?: versions.first()
                JSONObject().put("protocolVersion", version)
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "cordihost").put("version", "0.4.0"))
                    .put("instructions", "Android folders are user-selected. Use android_dirs first. Local paths are relative to ~/Share.")
            }
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", JSONArray().apply { tools.forEach { put(it.definition()) } })
            "tools/call" -> {
                val tool = tools.find { it.name == params.optString("name") }
                    ?: return rpcError(id, -32602, "Unknown tool")
                val values = try {
                    tool.arguments(if (params.has("arguments")) params.getJSONObject("arguments") else JSONObject())
                } catch (_: Exception) { return rpcError(id, -32602, "Invalid arguments") }
                try {
                    toolResult(perform(tool.command, values).toString(), false)
                } catch (failure: Exception) {
                    toolResult(describe(failure), true)
                }
            }
            else -> return rpcError(id, -32601, "Method not found")
        }
        val wire = envelope(id).put("result", result).toString()
        return if (wire.toByteArray().size < ConsoleCodec.BULK) frame(0, wire)
            else rpcError(id, -32001, "Response too large. Use android_pull or pagination.")
    }

    private fun envelope(id: Any) = JSONObject().put("jsonrpc", "2.0").put("id", id)
    private fun rpcError(id: Any, code: Int, text: String) =
        frame(0, envelope(id).put("error", JSONObject().put("code", code).put("message", text)).toString())
    private fun toolResult(text: String, error: Boolean) = JSONObject().put("isError", error)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))

    private fun describe(error: Exception) = when (error) {
        is CancellationException -> throw error
        is IllegalStateException, is IllegalArgumentException ->
            error.message?.takeIf { !it.contains("content://") }?.take(200) ?: "请求参数或会话状态有误"
        is SecurityException -> "目录授权已失效，请重新选择"
        is IOException -> "读写失败，请检查可用空间和文件权限"
        else -> "调用失败，请确认文件和应用可用"
    }

    private fun frame(status: Int, text: String): ByteArray {
        val bytes = text.toByteArray()
        if (bytes.size >= ConsoleCodec.BULK) return frame(1, "结果过大，请改用 cordi pull")
        return byteArrayOf(status.toByte()) + bytes
    }

    private companion object {
        val versions = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        val descriptions = mapOf(
            "remote" to "Android 目录别名和相对路径，如 d1/project",
            "local" to "当前工作区 ~/Share 下的相对路径，如 project/result.zip",
            "text" to "UTF-8 文本，保留换行",
            "after" to "上一页最后一个文件名。第一页省略",
            "url" to "完整 HTTPS 链接"
        )
        val tools = listOf(
            Tool("status", "查看运行环境、资源和已启用的 Android 能力"),
            Tool("dirs", "列出用户授权的手机目录别名与读写范围"),
            Tool("ls", "列出手机目录中的文件，按名称分页", listOf("remote"), listOf("after")),
            Tool("read", "读取手机中的小型 UTF-8 文本，较大文件用 pull", listOf("remote")),
            Tool("write", "在可写的手机目录中新建文本文件，不覆盖已有文件", listOf("remote", "text")),
            Tool("mkdir", "在可写的手机目录中新建子目录", listOf("remote")),
            Tool("pull", "把手机文件或目录递归复制到 ~/Share。省略目标时沿用原名", listOf("remote"), listOf("local")),
            Tool("push", "把 ~/Share 下的文件或目录复制到手机的新路径，不覆盖", listOf("local", "remote")),
            Tool("open", "请求用户选择 Android 应用打开 ~/Share 中的文件", listOf("local")),
            Tool("share", "请求用户通过 Android 分享 ~/Share 中的文件", listOf("local")),
            Tool("send", "请求用户通过 Android 系统选择器分享文本", listOf("text")),
            Tool("url", "请求用户打开 HTTPS 链接", listOf("url")),
            Tool("preview", "请求用户在手机浏览器中预览来宾 HTTP 服务", listOf("port"))
        )
    }
}
