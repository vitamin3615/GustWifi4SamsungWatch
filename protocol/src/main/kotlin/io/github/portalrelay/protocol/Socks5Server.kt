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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Fail-closed loopback RFC 1928 SOCKS5 server for Phone-side WebView ProxyController.
 *
 * Security & resource invariants:
 * - Binds strictly to IPv4 127.0.0.1 on an ephemeral port.
 * - Implements only NO_AUTH (0x00) and TCP CONNECT (0x01).
 * - Explicitly rejects BIND (0x02) and UDP ASSOCIATE (0x03) with 0x07 (Command Not Supported).
 * - Bounds concurrent connections via [maxConnections] to prevent thread/FD exhaustion.
 * - Enforces handshake timeout ([handshakeTimeoutMs]) and tunnel idle timeout ([idleTimeoutMs]).
 * - Tracks all open client sockets so [close] terminates active streams immediately.
 * - Fails closed: never opens a direct local socket if [transport] fails.
 */
class Socks5Server(
    private val transport: TunnelTransport,
    private val maxConnections: Int = 32,
    private val handshakeTimeoutMs: Int = 15_000,
    private val idleTimeoutMs: Int = 120_000,
    private val onEvent: (String) -> Unit = {},
) : Closeable {

    init {
        require(maxConnections in 1..256) { "maxConnections must be in 1..256" }
    }

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicLong(0)
    private val totalConnections = AtomicLong(0)
    private val connectionSlots = Semaphore(maxConnections)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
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
        onEvent("Tunnel listening on 127.0.0.1:${ss.localPort}")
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
                if (running.get()) onEvent("Proxy accept error: ${e.javaClass.simpleName}")
                break
            }
            if (!connectionSlots.tryAcquire()) {
                runCatching { client.close() }
                continue
            }
            totalConnections.incrementAndGet()
            try {
                executor.execute { handleClient(client) }
            } catch (_: Exception) {
                connectionSlots.release()
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        activeConnections.incrementAndGet()
        activeSockets.add(client)
        try {
            client.use { socket ->
                socket.tcpNoDelay = true
                socket.soTimeout = handshakeTimeoutMs
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()

                try {
                    if (!performGreeting(input, output)) return

                    val target = parseConnectRequest(input, output) ?: return
                    val stream = try {
                        transport.openStream(target)
                    } catch (e: TunnelConnectException) {
                        sendReply(output, e.socksReplyCode)
                        onEvent("Watch connection failed (code=${e.socksReplyCode})")
                        return
                    } catch (_: Exception) {
                        sendReply(output, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
                        onEvent("Watch tunnel unavailable")
                        return
                    }

                    stream.use { tunnel ->
                        sendReply(output, ChannelHeaderCodec.REPLY_SUCCEEDED)
                        socket.soTimeout = idleTimeoutMs
                        pipeBidirectional(socket, tunnel)
                    }
                } catch (_: EOFException) {
                    // Client closed cleanly during handshake
                } catch (_: SocketException) {
                    // Socket reset/closed
                } catch (_: IOException) {
                    // Timeout or broken pipe
                }
            }
        } finally {
            activeSockets.remove(client)
            activeConnections.decrementAndGet()
            connectionSlots.release()
        }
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
                    runCatching { TargetAddress.Domain(String(hostBytes, Charsets.UTF_8), port) }.getOrNull()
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
        output.write(byteArrayOf(0x05, replyCode, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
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
            // Upstream ended or timed out
        } finally {
            runCatching { tunnel.close() }
            try {
                downstream.get(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
                downstream.cancel(true)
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
            // Close all active client sockets immediately to unblock socket I/O
            for (sock in activeSockets) {
                runCatching { sock.close() }
            }
            activeSockets.clear()
            executor.shutdownNow()
        }
    }
}
