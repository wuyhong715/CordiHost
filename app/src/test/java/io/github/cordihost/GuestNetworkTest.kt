package io.github.cordihost

import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.GuestNetwork
import io.github.cordihost.terminal.NetworkAddress
import io.github.cordihost.host.NetworkMode
import io.github.cordihost.host.PreviewPort
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.PublicHttps
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class GuestNetworkTest {
    private val flowId = byteArrayOf(0, 0, 0, 42)
    private fun request(ip: String, port: Int): ByteArray {
        val address = InetAddress.getByName(ip).address
        return flowId + byteArrayOf(if (address.size == 4) 1 else 4) + address +
            byteArrayOf((port shr 8).toByte(), port.toByte())
    }

    @Test fun numericSocketsAndSystemDnsAreSeparate() {
        val (ipv4, length) = NetworkAddress.parse(request("1.1.1.1", 65535))!!
        assertEquals(11, length)
        assertTrue(ipv4.public)
        assertFalse(ipv4.isDns)
        val (ipv6, v6Length) = NetworkAddress.parse(request("2606:4700:4700::1111", 443))!!
        assertEquals(23, v6Length)
        assertTrue(ipv6.public)
        assertEquals(443, ipv6.port)
        val dns = NetworkAddress.parse(request("198.18.0.2", 53))!!.first
        assertTrue(dns.isDns)
        assertFalse(dns.public)
        assertFalse(NetworkAddress.parse(request("198.18.0.2", 80))!!.first.isDns)
        assertFalse(NetworkAddress.parse(request("1.1.1.1", 0))!!.first.public)
        assertNull(NetworkAddress.parse(ByteArray(10)))
        assertNull(NetworkAddress.parse(ByteArray(23)))
        assertNull(NetworkAddress.parse(request("::1", 65535).copyOf(22)))
    }

    @Test fun deniedRequestsFailBeforeNetworkIo() {
        for (mode in NetworkMode.entries) {
            val sent = mutableListOf<ByteArray>()
            GuestNetwork(mode, true) { sent.add(it) }.use { network ->
                network.receive(Packet("TCPOPEN", request("127.0.0.1", 9090)))
                network.receive(Packet("TCPOPEN", request("1.1.1.1", 443) + byteArrayOf(0)))
                if (mode != NetworkMode.INTERNET) {
                    network.receive(Packet("TCPOPEN", request("1.1.1.1", 443)))
                    network.receive(Packet("UDPTX", request("198.18.0.2", 53) + ByteArray(20)))
                }
                if (mode == NetworkMode.OFFLINE) network.receive(Packet("NETOPEN", flowId + "example.org".toByteArray()))
                assertEquals(when (mode) { NetworkMode.OFFLINE -> 4; NetworkMode.HTTPS -> 3; else -> 2 }, sent.size)
                sent.forEach { assertArrayEquals(ConsoleCodec.guest("NETDONE", flowId), it) }
            }
        }
    }

    @Test fun previewOnlyOffersLoopbackUrlsAndValidPorts() {
        assertEquals("http://127.0.0.1:8080/", PreviewPort(8080, 80).url)
        for (port in listOf(0, -1, 1023, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { PreviewPort(port, 80) }
        }
        for (port in listOf(0, -1, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { PreviewPort(8080, port) }
        }
    }

    @Test fun acceptOnlyDomainNamesWithoutPortsOrIpLiterals() {
        for (name in listOf("deb.debian.org", "github.com", "registry.npmjs.org")) {
            assertTrue(PublicHttps.domain(name))
        }
        for (name in listOf("127.0.0.1", "::1", "host.local", "abc", "x.example:443", "user@example.com",
            "bad..name", "example.org\n", "a".repeat(64) + ".org", "fed.lan")) {
            assertFalse(name, PublicHttps.domain(name))
        }
    }

    @Test fun denyLocalSpecialAndDocumentationAddresses() {
        for (name in listOf("127.0.0.1", "10.1.1.1", "169.254.1.2", "100.64.0.1", "172.31.1.2", "192.168.1.1",
            "::", "::1", "2001:db8::1", "2002:7f00:1::", "fc00::8", "::ffff:10.1.1.1", "fe80::42",
            "203.0.113.1", "224.0.0.1", "240.0.0.1", "198.18.1.1", "192.0.0.2", "192.0.2.10")) {
            assertFalse(name, PublicHttps.permitted(InetAddress.getByName(name)))
        }
        assertTrue(PublicHttps.permitted(InetAddress.getByName("1.1.1.1")))
        assertTrue(PublicHttps.permitted(InetAddress.getByName("192.0.78.9")))
        assertTrue(PublicHttps.permitted(InetAddress.getByName("2606:4700:4700::1111")))
    }

    @Test fun invalidRequestIsRejectedWithoutOpeningASocket() {
        val sent = mutableListOf<ByteArray>()
        val network = GuestNetwork { sent.add(it) }
        val id = byteArrayOf(0, 0, 0, 23)
        val packet = Packet("NETOPEN", id + "localhost".toByteArray())
        network.receive(packet)
        assertArrayEquals(ConsoleCodec.guest("NETDONE", id), sent.single())
        network.close()
        network.receive(packet)
        assertEquals(1, sent.size)
    }
}
