package io.github.cordihost

import io.github.cordihost.agent.LinuxMcpProtocol
import io.github.cordihost.host.Backend
import io.github.cordihost.host.HostState
import io.github.cordihost.host.Phase
import io.github.cordihost.terminal.TerminalHistory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxMcpProtocolTest {
    @Test fun exposesLinuxToolsAndWritesToActiveTerminal() = runBlocking {
        var sent = ""
        val output = TerminalHistory().also { it.append("abcdef".toByteArray()) }
        val protocol = LinuxMcpProtocol(
            { HostState(backend = Backend.PROOT, phase = Phase.ACTIVE) },
            { bytes -> sent = String(bytes); true },
            { _, _ -> true },
            { output }
        )
        val listing = protocol.handle(json("tools/list"))
        assertTrue(String(listing, 1, listing.size - 1).contains("linux_exec"))
        protocol.handle("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"linux_exec","arguments":{"command":"echo ok"}}}""".toByteArray())
        assertTrue(sent.contains("echo ok"))
        val page = protocol.handle("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"linux_read","arguments":{"cursor":"0","maxBytes":3}}}""".toByteArray())
        assertTrue(String(page).contains("abc"))
        assertTrue(String(page).contains("cursor") && String(page).contains(":3"))
        assertTrue(protocol.handle("""{"jsonrpc":"2.0","method":"notifications/initialized"}""".toByteArray()).contentEquals(byteArrayOf(2)))
    }

    private fun json(method: String) = JSONObject().put("jsonrpc", "2.0").put("id", 1)
        .put("method", method).toString().toByteArray()
}
