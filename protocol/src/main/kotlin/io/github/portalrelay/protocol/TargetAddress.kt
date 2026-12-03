package io.github.portalrelay.protocol

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Shared Wearable Data Layer paths and protocol constants between :wear and :phone.
 */
object PortalPaths {
    const val CHANNEL_SOCKS = "/portalrelay/socks"
    const val CHANNEL_BENCH_BURST = "/portalrelay/bench/burst"

    const val MSG_PORTAL_URL = "/portalrelay/msg/portal_url"
    const val MSG_WATCH_STATUS = "/portalrelay/msg/watch_status"
    const val MSG_VALIDATED = "/portalrelay/msg/validated"

    const val DEFAULT_PROBE_URL = "http://connectivitycheck.gstatic.com/generate_204"
    const val FALLBACK_PROBE_URL = "http://neverssl.com/"
    const val MAX_PORTAL_URL_LENGTH = 4096
}

/**
 * Destination target parsed from a SOCKS5 CONNECT request.
 * Supports IPv4 (ATYP=0x01), Domain (ATYP=0x03), and IPv6 (ATYP=0x04),
 * since captive portals routinely redirect to private IP literals as well as hostnames.
 */
sealed class TargetAddress {
    abstract val port: Int

    abstract fun hostForLogging(): String

    data class Ipv4(val address: ByteArray, override val port: Int) : TargetAddress() {
        init {
            require(address.size == 4) { "IPv4 address must be 4 bytes" }
            require(port in 1..65535) { "Invalid port: $port" }
        }

        fun toInetAddress(): InetAddress = Inet4Address.getByAddress(address)

        override fun hostForLogging(): String =
            address.joinToString(".") { (it.toInt() and 0xFF).toString() }

        override fun equals(other: Any?): Boolean =
            other is Ipv4 && port == other.port && address.contentEquals(other.address)

        override fun hashCode(): Int = 31 * address.contentHashCode() + port
    }

    data class Domain(val host: String, override val port: Int) : TargetAddress() {
        init {
            require(host.isNotEmpty() && host.toByteArray(Charsets.UTF_8).size <= 255) {
                "Domain length must be 1..255 bytes"
            }
            require(host.none { it.code <= 0x20 || it.code == 0x7F }) {
                "Domain contains forbidden control or whitespace characters"
            }
            require(port in 1..65535) { "Invalid port: $port" }
        }

        override fun hostForLogging(): String = host
    }

    data class Ipv6(val address: ByteArray, override val port: Int) : TargetAddress() {
        init {
            require(address.size == 16) { "IPv6 address must be 16 bytes" }
            require(port in 1..65535) { "Invalid port: $port" }
        }

        fun toInetAddress(): InetAddress = Inet6Address.getByAddress(address)

        override fun hostForLogging(): String = toInetAddress().hostAddress ?: "::"

        override fun equals(other: Any?): Boolean =
            other is Ipv6 && port == other.port && address.contentEquals(other.address)

        override fun hashCode(): Int = 31 * address.contentHashCode() + port
    }
}
