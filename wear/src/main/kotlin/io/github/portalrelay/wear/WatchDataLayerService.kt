package io.github.portalrelay.wear

import android.content.Context
import android.net.ConnectivityManager
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.portalrelay.protocol.ChannelHeaderCodec
import io.github.portalrelay.protocol.DestinationPolicy
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.TargetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-scoped tunnel handler so active ChannelClient streams are never interrupted
 * when Google Play Services unbinds the short-lived WearableListenerService.
 * Uses a dedicated bounded thread pool (isolated from Dispatchers.IO) and enforces
 * [DestinationPolicy] SSRF checks before opening any Watch-side socket.
 */
object WatchTunnelRouter {
    private const val MAX_SOCKS_CHANNELS = 28
    private const val MAX_DIAG_CHANNELS = 16
    private const val SOCKET_CONNECT_TIMEOUT_MS = 10_000
    private const val SOCKET_READ_TIMEOUT_MS = 60_000
    private const val DIAG_TIMEOUT_MS = 5_000L

    private val threadSeq = AtomicInteger(1)
    private val tunnelDispatcher = ThreadPoolExecutor(
        0,
        80,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "portalrelay-tunnel-${threadSeq.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
    ).asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + tunnelDispatcher)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val socksSlots = Semaphore(MAX_SOCKS_CHANNELS)
    private val diagSlots = Semaphore(MAX_DIAG_CHANNELS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    private class BlockedDestinationException : Exception("Blocked by destination policy")

    fun dispatchChannel(context: Context, channel: ChannelClient.Channel) {
        val appCtx = context.applicationContext
        val path = channel.path
        when {
            path.startsWith(PortalPaths.CHANNEL_SOCKS) -> {
                if (!socksSlots.tryAcquire()) {
                    PortalLogger.warn("SOCKS channel rejected: concurrency limit reached")
                    closeChannelAsync(appCtx, channel)
                    return
                }
                scope.launch {
                    try {
                        handleSocksChannel(appCtx, channel)
                    } finally {
                        socksSlots.release()
                    }
                }
            }
            path.startsWith(PortalPaths.CHANNEL_BENCH_BURST) -> {
                if (!diagSlots.tryAcquire()) {
                    closeChannelAsync(appCtx, channel)
                    return
                }
                scope.launch {
                    try {
                        handleBurstDiagnostic(appCtx, channel)
                    } finally {
                        diagSlots.release()
                    }
                }
            }
            else -> {
                closeChannelAsync(appCtx, channel)
            }
        }
    }

    /**
     * Immediately aborts all active Watch-side tunnel sockets when a session ends or is cancelled.
     */
    fun closeAllActiveTunnels() {
        val snapshot = activeSockets.toList()
        activeSockets.clear()
        for (sock in snapshot) {
            runCatching { sock.close() }
        }
    }

    private fun closeChannelAsync(context: Context, channel: ChannelClient.Channel) {
        cleanupScope.launch {
            runCatching { Wearable.getChannelClient(context).close(channel).await() }
        }
    }

    private suspend fun handleSocksChannel(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        var remoteSocket: Socket? = null
        var tunnelCounted = false
        try {
            val chIn = client.getInputStream(channel).await()
            val chOut = client.getOutputStream(channel).await()

            val target = try {
                ChannelHeaderCodec.readRequest(chIn)
            } catch (_: EOFException) {
                // Pre-warmed pooled channel closed unused — normal
                return
            } catch (_: IllegalArgumentException) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
                return
            }

            val wifiNet = PortalHoldService.activeWifiNetwork
            if (wifiNet == null) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_NETWORK_UNREACHABLE)
                PortalLogger.warn("SOCKS rejected (port=${target.port}): Wi-Fi not held")
                return
            }

            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val localAddrs = cm.getLinkProperties(wifiNet)
                ?.linkAddresses
                ?.map { it.address }
                ?.toSet()
                .orEmpty()

            val socket = try {
                val inetAddr = when (target) {
                    is TargetAddress.Ipv4 -> {
                        val addr = target.toInetAddress()
                        if (!DestinationPolicy.isAllowed(addr, target.port, localAddrs)) {
                            throw BlockedDestinationException()
                        }
                        addr
                    }
                    is TargetAddress.Ipv6 -> {
                        val addr = target.toInetAddress()
                        if (!DestinationPolicy.isAllowed(addr, target.port, localAddrs)) {
                            throw BlockedDestinationException()
                        }
                        addr
                    }
                    is TargetAddress.Domain -> {
                        val addrs = wifiNet.getAllByName(target.host)
                        if (addrs.isEmpty()) throw UnknownHostException(target.host)
                        val allowed = addrs.filter { DestinationPolicy.isAllowed(it, target.port, localAddrs) }
                        if (allowed.isEmpty()) throw BlockedDestinationException()
                        allowed.firstOrNull { it.address.size == 4 } ?: allowed.first()
                    }
                }
                wifiNet.socketFactory.createSocket().apply {
                    tcpNoDelay = true
                    soTimeout = SOCKET_READ_TIMEOUT_MS
                    connect(InetSocketAddress(inetAddr, target.port), SOCKET_CONNECT_TIMEOUT_MS)
                }
            } catch (_: BlockedDestinationException) {
                PortalLogger.warn("SOCKS blocked by destination policy (port=${target.port})")
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_NOT_ALLOWED_BY_RULESET)
                return
            } catch (_: UnknownHostException) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_HOST_UNREACHABLE)
                return
            } catch (_: ConnectException) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_CONNECTION_REFUSED)
                return
            } catch (_: IOException) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_GENERAL_FAILURE)
                return
            }

            remoteSocket = socket
            activeSockets.add(socket)
            PortalHoldService.onTunnelOpened(context)
            tunnelCounted = true

            ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_SUCCEEDED)

            val downJob = scope.launch {
                try {
                    copyLoop(socket.getInputStream(), chOut)
                } catch (_: IOException) {
                    // Closed or timed out
                } finally {
                    runCatching { chOut.close() }
                }
            }

            try {
                copyLoop(chIn, socket.getOutputStream())
            } catch (_: IOException) {
                // Closed
            } finally {
                runCatching { socket.shutdownOutput() }
                downJob.join()
            }
        } catch (_: IOException) {
            // Stream closed during teardown
        } catch (e: Exception) {
            PortalLogger.warn("Tunnel error", e)
        } finally {
            remoteSocket?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
            runCatching { client.close(channel).await() }
            if (tunnelCounted) {
                PortalHoldService.onTunnelClosed()
            }
        }
    }

    private suspend fun handleBurstDiagnostic(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        try {
            withTimeoutOrNull(DIAG_TIMEOUT_MS) {
                val chIn = client.getInputStream(channel).await()
                val chOut = client.getOutputStream(channel).await()
                val b = chIn.read()
                if (b != -1) {
                    chOut.write(b)
                    chOut.flush()
                }
            }
        } catch (_: Exception) {
            // Ignore diagnostic disconnects
        } finally {
            runCatching { client.close(channel).await() }
        }
    }

    private fun copyLoop(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            output.flush()
        }
    }
}

class WatchDataLayerService : WearableListenerService() {
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        WatchTunnelRouter.dispatchChannel(this, channel)
    }
}
