package io.github.portalrelay.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class DestinationPolicyTest {

    @Test
    fun allowsStandardCaptivePortalDestinations() {
        val allowed = listOf(
            "192.168.1.1" to 80,
            "10.0.0.1" to 8443,
            "172.16.0.1" to 8080,
            "100.64.0.1" to 443,
            "203.0.113.10" to 8880,
            "fd00::1" to 443,
            "2001:db8::1" to 80,
        )
        for ((ip, port) in allowed) {
            assertTrue(
                "Expected $ip:$port to be allowed",
                DestinationPolicy.isAllowed(InetAddress.getByName(ip), port),
            )
        }
    }

    @Test
    fun blocksLoopbackLinkLocalUnspecifiedMulticastAndBroadcast() {
        val blocked = listOf(
            "127.0.0.1",
            "127.255.255.254",
            "::1",
            "::ffff:127.0.0.1",
            "0.0.0.0",
            "0.1.2.3",
            "::",
            "::ffff:0.0.0.0",
            "169.254.169.254",
            "::ffff:169.254.169.254",
            "fe80::1",
            "224.0.0.1",
            "ff02::1",
            "255.255.255.255",
        )
        for (ip in blocked) {
            assertFalse(
                "Expected $ip:80 to be blocked",
                DestinationPolicy.isAllowed(InetAddress.getByName(ip), 80),
            )
        }
    }

    @Test
    fun blocksWatchOwnInterfaceAddressesIncludingIpv4MappedIpv6() {
        val watchIp = InetAddress.getByName("192.168.1.42")
        val gatewayIp = InetAddress.getByName("192.168.1.1")
        val localAddrs = setOf(watchIp)

        assertFalse(DestinationPolicy.isAllowed(watchIp, 80, localAddrs))
        assertFalse(DestinationPolicy.isAllowed(InetAddress.getByName("::ffff:192.168.1.42"), 80, localAddrs))
        assertTrue(DestinationPolicy.isAllowed(gatewayIp, 80, localAddrs))
    }

    @Test
    fun blocksDangerousNonWebDaemonPortsAndInvalidPorts() {
        val target = InetAddress.getByName("192.168.1.1")
        val blockedPorts = listOf(-1, 0, 21, 22, 23, 25, 110, 135, 139, 143, 445, 3306, 5432, 5555, 6379, 65536)
        for (port in blockedPorts) {
            assertFalse("Expected port $port to be blocked", DestinationPolicy.isAllowed(target, port))
        }
        assertTrue(DestinationPolicy.isAllowed(target, 80))
        assertTrue(DestinationPolicy.isAllowed(target, 443))
        assertTrue(DestinationPolicy.isAllowed(target, 8443))
    }
}
