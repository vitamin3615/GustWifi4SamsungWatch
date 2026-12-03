package io.github.portalrelay.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PooledChannelTunnelTransportTest {

    private fun makeLoopbackRawChannel(
        replyCode: Byte = ChannelHeaderCodec.REPLY_SUCCEEDED,
        onClosed: () -> Unit = {},
    ): Pair<RawChannel, ByteArrayOutputStream> {
        val capturedRequest = ByteArrayOutputStream()
        val responseBytes = ByteArrayOutputStream().also {
            ChannelHeaderCodec.writeResponse(it, replyCode)
            it.write("HELLO".toByteArray())
        }.toByteArray()
        val ch = object : RawChannel {
            override val input = ByteArrayInputStream(responseBytes)
            override val output = capturedRequest
            override fun close() = onClosed()
        }
        return ch to capturedRequest
    }

    @Test
    fun preWarmsPoolAndReusesIdleChannels() {
        val opened = AtomicInteger(0)
        val closed = AtomicInteger(0)
        val transport = PooledChannelTunnelTransport(
            opener = {
                opened.incrementAndGet()
                makeLoopbackRawChannel(onClosed = { closed.incrementAndGet() }).first
            },
            poolSize = 3,
        )

        // Wait briefly for background pre-warm
        Thread.sleep(100)
        val preWarmed = opened.get()
        assertTrue("Expected pool to pre-warm at least 1 channel, got $preWarmed", preWarmed >= 1)

        val stream = transport.openStream(TargetAddress.Domain("portal.local", 80))
        val payload = stream.input.readBytes().decodeToString()
        assertEquals("HELLO", payload)
        stream.close()

        transport.close()
        assertEquals(opened.get(), closed.get())
    }

    @Test
    fun discardsStaleIdleChannels() {
        val clock = AtomicLong(1_000L)
        val opened = AtomicInteger(0)
        val closed = AtomicInteger(0)

        val transport = PooledChannelTunnelTransport(
            opener = {
                opened.incrementAndGet()
                makeLoopbackRawChannel(onClosed = { closed.incrementAndGet() }).first
            },
            poolSize = 2,
            maxIdleAgeMs = 5_000L,
            clockMs = { clock.get() },
        )
        Thread.sleep(100)
        val before = opened.get()

        // Advance clock past maxIdleAgeMs so pooled channels are stale
        clock.set(20_000L)
        transport.openStream(TargetAddress.Ipv4(byteArrayOf(10, 0, 0, 1), 80)).use {
            assertEquals("HELLO", it.input.readBytes().decodeToString())
        }
        assertTrue("Expected fresh channel open after stale eviction", opened.get() > before)
        assertTrue("Expected stale channels to be closed", closed.get() >= 1)
        transport.close()
    }

    @Test
    fun failsClosedOnWatchErrorReply() {
        val transport = PooledChannelTunnelTransport(
            opener = {
                makeLoopbackRawChannel(replyCode = ChannelHeaderCodec.REPLY_NETWORK_UNREACHABLE).first
            },
            poolSize = 1,
        )
        val ex = assertThrows(TunnelConnectException::class.java) {
            transport.openStream(TargetAddress.Domain("example.com", 443))
        }
        assertEquals(ChannelHeaderCodec.REPLY_NETWORK_UNREACHABLE, ex.socksReplyCode)
        transport.close()
    }
}
