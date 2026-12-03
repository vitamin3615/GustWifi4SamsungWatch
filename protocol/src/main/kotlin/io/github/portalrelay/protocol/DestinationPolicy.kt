package io.github.portalrelay.protocol

import java.net.InetAddress

/**
 * Watch-side egress destination policy preventing SSRF against Watch loopback services,
 * Wireless ADB, link-local metadata endpoints, and the Watch's own interface addresses,
 * while preserving full compatibility with RFC 1918 / CGNAT / ULA / public captive portals.
 */
object DestinationPolicy {

    private val BLOCKED_PORTS = setOf(
        21,   // FTP
        22,   // SSH
        23,   // Telnet
        25,   // SMTP
        110,  // POP3
        135,  // MSRPC
        139,  // NetBIOS
        143,  // IMAP
        445,  // SMB
        3306, // MySQL
        5432, // PostgreSQL
        5555, // ADB over TCP
        6379, // Redis
    )

    fun isAllowed(
        inetAddr: InetAddress,
        port: Int,
        localInterfaceAddrs: Set<InetAddress> = emptySet(),
    ): Boolean {
        if (port !in 1..65535 || port in BLOCKED_PORTS) return false

        val raw = inetAddr.address
        if (inetAddr.isLoopbackAddress ||
            inetAddr.isAnyLocalAddress ||
            inetAddr.isLinkLocalAddress ||
            inetAddr.isMulticastAddress ||
            localInterfaceAddrs.any { it.address.contentEquals(raw) }
        ) {
            return false
        }

        // Block IPv4 limited broadcast 255.255.255.255 and 0.0.0.0/8 ("this network")
        if (raw.size == 4) {
            if (raw.all { it == 0xFF.toByte() }) return false
            if (raw[0] == 0.toByte()) return false
        }

        // Unwrap IPv4-mapped IPv6 (::ffff:a.b.c.d) and check against IPv4 rules
        if (raw.size == 16 &&
            (0..9).all { raw[it] == 0.toByte() } &&
            raw[10] == 0xFF.toByte() &&
            raw[11] == 0xFF.toByte()
        ) {
            val mappedV4 = InetAddress.getByAddress(raw.copyOfRange(12, 16))
            return isAllowed(mappedV4, port, localInterfaceAddrs)
        }

        return true
    }
}
