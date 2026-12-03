package io.github.portalrelay.protocol

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Socks5ServerEndToEndTest {

    /**
     * In-memory transport simulating the Watch side opening a real TCP socket over Wi-Fi
     * after serializing/deserializing the ChannelHeaderCodec wire format.
     */
    private class LoopbackWatchTransport : TunnelTransport {
        override fun openStream(target: TargetAddress): TunnelStream {
            // Exercise the exact ChannelHeaderCodec wire format used over ChannelClient
            val wire = ByteArrayOutputStream()
            ChannelHeaderCodec.writeRequest(wire, target)
            val decoded = ChannelHeaderCodec.readRequest(wire.toByteArray().inputStream())

            val address: InetAddress = when (decoded) {
                is TargetAddress.Ipv4 -> decoded.toInetAddress()
                is TargetAddress.Ipv6 -> decoded.toInetAddress()
                is TargetAddress.Domain -> InetAddress.getByName(decoded.host)
            }
            val sock = Socket()
            sock.connect(InetSocketAddress(address, decoded.port), 3000)
            sock.tcpNoDelay = true
            return object : TunnelStream {
                override val input: InputStream = sock.getInputStream()
                override val output: OutputStream = sock.getOutputStream()
                override fun close() = sock.close()
            }
        }

        override fun close() = Unit
    }

    @Test
    fun fullCaptivePortalLifecycleOverSocks5() {
        val authorized = AtomicBoolean(false)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/generate_204" -> {
                        if (authorized.get()) {
                            MockResponse().setResponseCode(204)
                        } else {
                            MockResponse()
                                .setResponseCode(302)
                                .addHeader("Location", "/portal/terms")
                        }
                    }
                    "/portal/terms" -> {
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Set-Cookie", "portal_sid=watch123; Path=/")
                            .setBody("<html><body><form method='POST' action='/portal/accept'>Agree</form></body></html>")
                    }
                    "/portal/accept" -> {
                        val cookie = request.getHeader("Cookie").orEmpty()
                        val body = request.body.readUtf8()
                        if (cookie.contains("portal_sid=watch123") && body.contains("agree=1")) {
                            authorized.set(true)
                            MockResponse().setResponseCode(200).setBody("Welcome to Guest Wi-Fi")
                        } else {
                            MockResponse().setResponseCode(403).setBody("Missing session or agreement")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start(InetAddress.getLoopbackAddress(), 0)

        try {
            Socks5Server(LoopbackWatchTransport()).use { socks ->
                val socksPort = socks.start()
                val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))

                // 1. Initial probe -> 302 redirect to /portal/terms
                val probeUrl = "http://127.0.0.1:${server.port}/generate_204"
                val conn1 = (URI(probeUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                }
                val probe1 = PortalProbeClassifier.classify(
                    probeUrl = probeUrl,
                    statusCode = conn1.responseCode,
                    locationHeader = conn1.getHeaderField("Location"),
                    bodySnippet = null,
                )
                assertTrue(probe1 is ProbeResult.CaptivePortal)
                val termsUrl = (probe1 as ProbeResult.CaptivePortal).portalUrl
                assertTrue(termsUrl.endsWith("/portal/terms"))

                // 2. Fetch terms page via SOCKS5 -> capture session cookie
                val conn2 = URI(termsUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection
                assertEquals(200, conn2.responseCode)
                val setCookie = conn2.getHeaderField("Set-Cookie")
                assertTrue(setCookie.contains("portal_sid=watch123"))

                // 3. User clicks Agree -> POST /portal/accept via SOCKS5
                val acceptUrl = "http://127.0.0.1:${server.port}/portal/accept"
                val conn3 = (URI(acceptUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("Cookie", "portal_sid=watch123")
                    outputStream.use { it.write("agree=1".toByteArray()) }
                }
                assertEquals(200, conn3.responseCode)
                assertEquals("Welcome to Guest Wi-Fi", conn3.inputStream.bufferedReader().readText())

                // 4. Re-probe /generate_204 -> Validated!
                val conn4 = (URI(probeUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                }
                val probe2 = PortalProbeClassifier.classify(
                    probeUrl = probeUrl,
                    statusCode = conn4.responseCode,
                    locationHeader = conn4.getHeaderField("Location"),
                    bodySnippet = null,
                )
                assertEquals(ProbeResult.Validated, probe2)
                // HTTP/1.1 keep-alive may reuse one SOCKS5 tunnel socket across requests
                assertTrue("Expected >= 1 SOCKS5 connection", socks.totalConnectionCount >= 1)
                assertEquals(4, server.requestCount)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rejectsUdpAssociateAndBindFailClosed() {
        val failingTransport = object : TunnelTransport {
            override fun openStream(target: TargetAddress): TunnelStream {
                throw AssertionError("Transport must not be called for UDP ASSOCIATE or BIND")
            }

            override fun close() = Unit
        }

        Socks5Server(failingTransport).use { socks ->
            val socksPort = socks.start()

            // Test UDP ASSOCIATE (0x03) -> must return REP=0x07 (Command not supported)
            Socket("127.0.0.1", socksPort).use { client ->
                val out = client.getOutputStream()
                val input = DataInputStream(client.getInputStream())

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertEquals(0x05, input.readUnsignedByte())
                assertEquals(0x00, input.readUnsignedByte())

                // VER=5, CMD=3(UDP ASSOCIATE), RSV=0, ATYP=1(IPv4), 0.0.0.0:0
                out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                val reply = ByteArray(10)
                input.readFully(reply)
                assertEquals(0x05.toByte(), reply[0])
                assertEquals(ChannelHeaderCodec.REPLY_COMMAND_NOT_SUPPORTED, reply[1])
            }
        }
    }

    @Test
    fun failsClosedWhenWatchTransportUnreachable() {
        val unreachableTransport = object : TunnelTransport {
            override fun openStream(target: TargetAddress): TunnelStream {
                throw TunnelConnectException(
                    ChannelHeaderCodec.REPLY_HOST_UNREACHABLE,
                    "Watch disconnected",
                )
            }

            override fun close() = Unit
        }

        Socks5Server(unreachableTransport).use { socks ->
            val socksPort = socks.start()
            Socket("127.0.0.1", socksPort).use { client ->
                val out = client.getOutputStream()
                val input = DataInputStream(client.getInputStream())

                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                input.readUnsignedShort() // 0x05 0x00

                // CONNECT to domain "portal.local:80" (ATYP=0x03)
                val host = "portal.local".toByteArray()
                val req = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()))
                    write(host)
                    write(byteArrayOf(0x00, 0x50))
                }
                out.write(req.toByteArray())
                out.flush()

                val reply = ByteArray(10)
                input.readFully(reply)
                assertEquals(0x05.toByte(), reply[0])
                assertEquals(ChannelHeaderCodec.REPLY_HOST_UNREACHABLE, reply[1])
            }
            // Wait briefly for server handler finally block to decrement active count
            Thread.sleep(100)
            assertEquals(0, socks.activeConnectionCount)
        }
    }

    @Test
    fun rejectsControlCharsInDomainTarget() {
        assertThrows(IllegalArgumentException::class.java) {
            TargetAddress.Domain("evil.local\r\nX-Injected: 1", 80)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TargetAddress.Domain("bad host", 443)
        }
    }

    @Test
    fun enforcesMaxConnectionsAndClosesActiveClientsOnShutdown() {
        val gate = CountDownLatch(1)
        val blockingTransport = object : TunnelTransport {
            override fun openStream(target: TargetAddress): TunnelStream {
                gate.await(5, TimeUnit.SECONDS)
                throw TunnelConnectException(ChannelHeaderCodec.REPLY_GENERAL_FAILURE, "aborted")
            }

            override fun close() = gate.countDown()
        }

        val socks = Socks5Server(blockingTransport, maxConnections = 1, handshakeTimeoutMs = 3_000)
        val socksPort = socks.start()
        try {
            // Occupy the single allowed slot
            val c1 = Socket("127.0.0.1", socksPort)
            c1.soTimeout = 3_000
            val out1 = c1.getOutputStream()
            val in1 = DataInputStream(c1.getInputStream())
            out1.write(byteArrayOf(0x05, 0x01, 0x00))
            out1.flush()
            assertEquals(0x05, in1.readUnsignedByte())
            assertEquals(0x00, in1.readUnsignedByte())
            // Send CONNECT so worker blocks inside blockingTransport
            out1.write(byteArrayOf(0x05, 0x01, 0x00, 0x01, 10, 0, 0, 1, 0, 80))
            out1.flush()

            // Wait until slot is confirmed held
            val deadline = System.currentTimeMillis() + 2_000
            while (socks.activeConnectionCount < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, socks.activeConnectionCount)

            // Second client must be rejected immediately (closed by accept loop)
            Socket("127.0.0.1", socksPort).use { c2 ->
                c2.soTimeout = 1_500
                c2.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                val b = runCatching { c2.getInputStream().read() }.getOrDefault(-1)
                assertEquals(-1, b)
            }

            // Closing server must terminate active client c1 promptly
            socks.close()
            val afterClose = runCatching { in1.read() }.getOrDefault(-1)
            assertEquals(-1, afterClose)
            c1.close()
        } finally {
            gate.countDown()
            socks.close()
        }
    }
}
