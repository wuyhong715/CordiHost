package io.github.cordihost.terminal

import java.net.InetAddress

/** Numeric addresses are taken from the guest TUN device. Never re-resolve
 * this endpoint or accept a guest-supplied string as a socket address. */
internal data class NetworkAddress(val ip: InetAddress, val port: Int) {
    val isDns: Boolean get() = port == 53 && ip.address.contentEquals(byteArrayOf(-58, 18, 0, 2))
    val public: Boolean get() = port in 1..65535 && PublicHttps.permitted(ip)

    companion object {
        fun parse(bytes: ByteArray): Pair<NetworkAddress, Int>? {
            if (bytes.size < 11) return null
            val length = when (bytes[4].toInt()) { 1 -> 4; 4 -> 16; else -> return null }
            val end = 5 + length
            if (bytes.size < end + 2) return null
            val ip = InetAddress.getByAddress(bytes.copyOfRange(5, end))
            if (ip.address.size != length) return null
            val port = ((bytes[end].toInt() and 255) shl 8) or (bytes[end + 1].toInt() and 255)
            return NetworkAddress(ip, port) to (end + 2)
        }
    }
}

/** The 0.1 CONNECT transport intentionally accepts only named public HTTPS
 * endpoints. Every numeric result is filtered again before connecting. */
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
                !(a == 172 && b in 16..31) &&
                !(a == 192 && (b == 168 || b == 0 && (c == 0 || c == 2) || b == 88 && c == 99)) &&
                !(a == 198 && (b in 18..19 || b == 51 && c == 100)) && !(a == 203 && b == 0 && c == 113)
            16 -> a in 32..63 && !(a == 32 && (b == 2 || b == 1 && (c == 0 || c == 13 && parts[3] == 184))) &&
                !(a == 63 && b == 255 && c < 16)
            else -> false
        }
    }
}
