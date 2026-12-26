package io.github.cordihost

import io.github.cordihost.terminal.ConsoleCodec
import io.github.cordihost.terminal.GuestNetwork
import io.github.cordihost.terminal.Packet
import io.github.cordihost.terminal.PublicHttps
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class GuestNetworkTest {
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
            "203.0.113.1", "224.0.0.1", "240.0.0.1", "198.18.1.1")) {
            assertFalse(name, PublicHttps.permitted(InetAddress.getByName(name)))
        }
        assertTrue(PublicHttps.permitted(InetAddress.getByName("1.1.1.1")))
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
