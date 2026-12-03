package io.github.portalrelay.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress

class ChannelHeaderCodecTest {

    @Test
    fun roundTripIpv4() {
        val target = TargetAddress.Ipv4(byteArrayOf(192.toByte(), 168.toByte(), 1, 1), 8080)
        val out = ByteArrayOutputStream()
        ChannelHeaderCodec.writeRequest(out, target)
        val decoded = ChannelHeaderCodec.readRequest(ByteArrayInputStream(out.toByteArray()))
        assertEquals(target, decoded)
        assertEquals("192.168.1.1", decoded.hostForLogging())
    }

    @Test
    fun roundTripDomain() {
        val target = TargetAddress.Domain("portal.gym-guest.local", 443)
        val out = ByteArrayOutputStream()
        ChannelHeaderCodec.writeRequest(out, target)
        val decoded = ChannelHeaderCodec.readRequest(ByteArrayInputStream(out.toByteArray()))
        assertEquals(target, decoded)
    }

    @Test
    fun roundTripIpv6() {
        val addr = InetAddress.getByName("fe80::1").address
        val target = TargetAddress.Ipv6(addr, 80)
        val out = ByteArrayOutputStream()
        ChannelHeaderCodec.writeRequest(out, target)
        val decoded = ChannelHeaderCodec.readRequest(ByteArrayInputStream(out.toByteArray()))
        assertEquals(target, decoded)
    }

    @Test
    fun roundTripResponseCodes() {
        val out = ByteArrayOutputStream()
        ChannelHeaderCodec.writeResponse(out, ChannelHeaderCodec.REPLY_HOST_UNREACHABLE)
        val code = ChannelHeaderCodec.readResponse(ByteArrayInputStream(out.toByteArray()))
        assertEquals(ChannelHeaderCodec.REPLY_HOST_UNREACHABLE, code)
    }

    @Test
    fun rejectsUnknownVersion() {
        val bad = byteArrayOf(0x09, 0x01, 127, 0, 0, 1, 0, 80)
        assertThrows(IllegalArgumentException::class.java) {
            ChannelHeaderCodec.readRequest(ByteArrayInputStream(bad))
        }
    }
}
