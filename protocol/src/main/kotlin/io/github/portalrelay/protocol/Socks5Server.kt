package io.github.portalrelay.protocol

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Fail-closed loopback RFC 1928 SOCKS5 server for Phone-side WebView ProxyController.
 *
 * Security & correctness invariants:
 * - Binds strictly to 127.0.0.1 (loopback only).
 * - Implements only NO_AUTH (0x00) and TCP CONNECT (0x01).
 * - Explicitly rejects BIND (0x02) and UDP ASSOCIATE (0x03) with 0x07 (Command Not Supported),
 *   causing Chromium to disable QUIC/UDP and route all traffic over TCP.
 * - Supports IPv4 (0x01), Domain (0x03 — remote DNS on watch), and IPv6 (0x04).
 * - Fails closed: never opens a direct local socket if [transport] fails.
 */
class Socks5Server(
    private val transport: TunnelTransport,
    private val onEvent: (String) -> Unit = {},
) : Closeable {

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicLong(0)
    private val totalConnections = AtomicLong(0)
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "portalrelay-socks5").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val activeConnectionCount: Long
        get() = activeConnections.get()

    val totalConnectionCount: Long
        get() = totalConnections.get()

    fun start(bindPort: Int = 0): Int {
        check(running.compareAndSet(false, true)) { "Socks5Server already started" }
        // Explicitly bind IPv4 127.0.0.1 (InetAddress.getLoopbackAddress() can return ::1 on Android 17)
        val ipv4Loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val ss = ServerSocket(bindPort, 64, ipv4Loopback)
        serverSocket = ss
        onEvent("SOCKS5 listening on 127.0.0.1:${ss.localPort}")
        executor.execute { acceptLoop(ss) }
        return ss.localPort
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val client = try {
                ss.accept()
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) onEvent("SOCKS5 accept error: ${e.message}")
                break
            }
            totalConnections.incrementAndGet()
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        activeConnections.incrementAndGet()
        client.use { socket ->
            socket.tcpNoDelay = true
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            try {
                if (!performGreeting(input, output)) return

                val target = parseConnectRequest(input, output) ?: return
                val stream = try {
                    transport.openStream(target)
                } catch (e: TunnelConnectException) {
                    sendReply(output, e.socksReplyCode)
                    onEvent("CONNECT ${target.hostForLogging()}:${target.port} failed (${e.message})")
                    return
                } catch (e: Exception) {
                    sendReply(output, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
                    onEvent("CONNECT ${target.hostForLogging()}:${target.port} error (${e.message})")
                    return
                }

                stream.use { tunnel ->
                    sendReply(output, ChannelHeaderCodec.REPLY_SUCCEEDED)
                    pipeBidirectional(socket, tunnel)
                }
            } catch (_: EOFException) {
                // Client closed cleanly during handshake
            } catch (_: SocketException) {
                // Socket reset/closed
            } catch (e: Exception) {
                onEvent("SOCKS5 client error: ${e.message}")
            }
        }
        activeConnections.decrementAndGet()
    }

    private fun performGreeting(input: DataInputStream, output: OutputStream): Boolean {
        val ver = input.readUnsignedByte()
        if (ver != 0x05) return false
        val nMethods = input.readUnsignedByte()
        val methods = ByteArray(nMethods)
        input.readFully(methods)
        val supportsNoAuth = methods.any { it == 0x00.toByte() }
        if (!supportsNoAuth) {
            output.write(byteArrayOf(0x05, 0xFF.toByte()))
            output.flush()
            return false
        }
        output.write(byteArrayOf(0x05, 0x00))
        output.flush()
        return true
    }

    private fun parseConnectRequest(input: DataInputStream, output: OutputStream): TargetAddress? {
        val ver = input.readUnsignedByte()
        val cmd = input.readUnsignedByte()
        input.readUnsignedByte() // RSV
        val atyp = input.readUnsignedByte()

        if (ver != 0x05) {
            sendReply(output, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
            return null
        }

        // Parse address even if command is unsupported so we drain the request cleanly.
        val parsedTarget: TargetAddress? = when (atyp) {
            0x01 -> {
                val addr = ByteArray(4)
                input.readFully(addr)
                val port = input.readUnsignedShort()
                if (port in 1..65535) TargetAddress.Ipv4(addr, port) else null
            }
            0x03 -> {
                val len = input.readUnsignedByte()
                val hostBytes = ByteArray(len)
                input.readFully(hostBytes)
                val port = input.readUnsignedShort()
                if (len > 0 && port in 1..65535) {
                    TargetAddress.Domain(String(hostBytes, Charsets.UTF_8), port)
                } else {
                    null
                }
            }
            0x04 -> {
                val addr = ByteArray(16)
                input.readFully(addr)
                val port = input.readUnsignedShort()
                if (port in 1..65535) TargetAddress.Ipv6(addr, port) else null
            }
            else -> {
                sendReply(output, ChannelHeaderCodec.REPLY_ADDRESS_TYPE_NOT_SUPPORTED)
                return null
            }
        }

        if (cmd != 0x01) {
            // Explicitly reject BIND (0x02) and UDP ASSOCIATE (0x03) so QUIC falls back to TCP.
            sendReply(output, ChannelHeaderCodec.REPLY_COMMAND_NOT_SUPPORTED)
            return null
        }

        if (parsedTarget == null) {
            sendReply(output, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
            return null
        }

        return parsedTarget
    }

    private fun sendReply(output: OutputStream, replyCode: Byte) {
        // VER=5, REP=replyCode, RSV=0, ATYP=IPv4(1), BND.ADDR=0.0.0.0, BND.PORT=0
        output.write(
            byteArrayOf(0x05, replyCode, 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        )
        output.flush()
    }

    private fun pipeBidirectional(client: Socket, tunnel: TunnelStream) {
        val downstream = executor.submit {
            try {
                copyStream(tunnel.input, client.getOutputStream())
                runCatching { client.shutdownOutput() }
            } catch (_: IOException) {
                runCatching { client.close() }
            }
        }
        try {
            copyStream(client.getInputStream(), tunnel.output)
        } catch (_: IOException) {
            // Upstream ended or reset
        } finally {
            runCatching { tunnel.close() }
            try {
                downstream.get()
            } catch (_: Exception) {
                // Ignore cancellation/errors during teardown
            }
        }
    }

    private fun copyStream(source: InputStream, sink: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = source.read(buffer)
            if (read <= 0) break
            sink.write(buffer, 0, read)
            sink.flush()
        }
    }

    override fun close() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            serverSocket = null
            executor.shutdownNow()
        }
    }
}
