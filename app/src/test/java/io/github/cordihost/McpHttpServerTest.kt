package io.github.cordihost

import io.github.cordihost.agent.McpHttpServer
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpHttpServerTest {
    @Test fun loopbackEndpointsRequireIndependentBearerTokens() = runBlocking {
        val server = McpHttpServer()
        try {
            val state = server.start(
                android = { byteArrayOf(0) + "{\"ok\":\"android\"}".toByteArray() },
                linux = { byteArrayOf(0) + "{\"ok\":\"linux\"}".toByteArray() }
            )
            val android = state.android!!
            val linux = state.linux!!
            assertTrue(android.token != linux.token)
            assertEquals("{\"ok\":\"android\"}", request(android.url, android.token))
            assertEquals(401, status(android.url, linux.token))
            assertEquals(401, status(android.url, null))
            val rotated = server.rotate(android.path).android!!
            assertTrue(rotated.token != android.token)
            assertEquals(401, status(android.url, android.token))
            assertEquals("{\"ok\":\"android\"}", request(rotated.url, rotated.token))
        } finally {
            server.stop()
        }
    }

    private fun request(url: String, token: String): String {
        val connection = open(url, token)
        connection.outputStream.use { it.write("{}".toByteArray(StandardCharsets.UTF_8)) }
        assertEquals(200, connection.responseCode)
        return connection.inputStream.bufferedReader().readText()
    }

    private fun status(url: String, token: String?): Int {
        val connection = open(url, token)
        connection.outputStream.use { it.write("{}".toByteArray(StandardCharsets.UTF_8)) }
        return connection.responseCode
    }

    private fun open(url: String, token: String?): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json")
        token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
        return connection
    }
}
