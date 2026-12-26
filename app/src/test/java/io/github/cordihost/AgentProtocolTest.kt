package io.github.cordihost

import io.github.cordihost.agent.AgentProtocol
import io.github.cordihost.agent.checkedWebLink
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentProtocolTest {
    private val calls = mutableListOf<Pair<String, Map<String, String>>>()
    private val protocol = AgentProtocol { command, args ->
        calls += command to args
        when (command) {
            "read" -> JSONObject().put("text", "手机中的中文\nnote")
            "dirs" -> error("访问未开启")
            "push" -> throw SecurityException("content://secret/location")
            else -> JSONObject().put("ok", true)
        }
    }

    private fun send(input: String, expected: Int = 0): String {
        val bytes = runBlocking { protocol.handle(input.toByteArray()) }
        val body = String(bytes, 1, bytes.size - 1, Charsets.UTF_8)
        assertEquals(body, expected, bytes[0].toInt())
        return body
    }

    private fun rpc(method: String, params: String = "{}"): JSONObject = JSONObject(
        send("""J{"jsonrpc":"2.0","id":"q1","method":"$method","params":$params}""")
    ).also { assertEquals("q1", it.getString("id")) }

    @Test fun cliPreservesUnicodeAndArgBoundaries() {
        assertTrue(send("Chelp").contains("cordi push <local> <remote>"))
        assertEquals("手机中的中文\nnote", send("Cread\u0000d1/项目 A/说明.md"))
        assertEquals("d1/项目 A/说明.md", calls.single().second["remote"])
        send("Cwrite\u0000d1/new.txt\u0000one\ntwo")
        assertEquals("one\ntwo", calls.last().second["text"])
        send("Cpush\u0000one", 1)
        send("Cstatus\u0000extra", 1)
        send("Cunknown", 1)
        send("C" + "a".repeat(65536), 1)
        assertEquals(2, calls.size)
    }

    @Test fun stdioNegotiatesVersionAndDescribesClosedToolSet() {
        val init = rpc("initialize", """{"protocolVersion":"2025-06-18"}""").getJSONObject("result")
        assertEquals("2025-06-18", init.getString("protocolVersion"))
        assertTrue(init.getJSONObject("capabilities").has("tools"))
        val tools = rpc("tools/list").getJSONObject("result").getJSONArray("tools")
        val names = (0 until tools.length()).map { index ->
            val definition = tools.getJSONObject(index)
            assertFalse(definition.getJSONObject("inputSchema").getBoolean("additionalProperties"))
            definition.getString("name")
        }
        assertEquals(13, names.distinct().size)
        assertTrue(names.containsAll(listOf("android_pull", "android_push", "android_preview", "android_status")))
        assertFalse(names.contains("android_shell"))
        assertEquals(-32601, rpc("unknown").getJSONObject("error").getInt("code"))
        assertTrue(calls.isEmpty())
    }

    @Test fun stdioRejectsInvalidOrUnacknowledgedCallsBeforeDispatch() {
        assertEquals("", send("""J{"jsonrpc":"2.0","method":"tools/call","params":{"name":"android_dirs"}}""", 2))
        assertEquals(-32700, JSONObject(send("J{")).getJSONObject("error").getInt("code"))
        for (params in listOf(
            """{"name":"android_preview","arguments":{"port":0}}""",
            """{"name":"android_preview","arguments":{"port":"8080"}}""",
            """{"name":"android_mkdir","arguments":{}}""",
            """{"name":"android_write","arguments":{"remote":"d1/file","text":false}}""",
            """{"name":"android_status","arguments":{"anything":true}}""",
            """{"name":"android_unknown"}"""
        )) assertEquals(-32602, rpc("tools/call", params).getJSONObject("error").getInt("code"))
        assertTrue(calls.isEmpty())
    }

    @Test fun toolResultsAndErrorsAreSeparateFromProtocolErrors() {
        val ok = rpc("tools/call", """{"name":"android_preview","arguments":{"port":8000}}""")
        assertFalse(ok.getJSONObject("result").getBoolean("isError"))
        assertEquals("8000", calls.single().second["port"])
        val denied = rpc("tools/call", """{"name":"android_dirs"}""").getJSONObject("result")
        assertTrue(denied.getBoolean("isError"))
        assertTrue(denied.toString().contains("访问未开启"))
        assertFalse(send("Cpush\u0000local\u0000d1/out", 1).contains("secret"))
    }

    @Test fun browserAllowsOnlyHttpsLinksWithoutCredentials() {
        assertEquals("https://example.org/test?q=1", checkedWebLink("https://example.org/test?q=1"))
        for (link in listOf("javascript:alert(1)", "file:///tmp/file", "http://example.org", "intent://app",
            "https://user:pass@example.org", "https://example.org:65536", "https://host\\@example.org",
            "https://example.org/\u202etest", "https:///example.org")) {
            assertThrows(IllegalArgumentException::class.java) { checkedWebLink(link) }
        }
    }
}
