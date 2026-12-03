package io.github.portalrelay.wear

import android.content.Context
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import io.github.portalrelay.protocol.ChannelHeaderCodec
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.TargetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

/**
 * Process-scoped tunnel handler so active ChannelClient streams are never interrupted
 * when Google Play Services unbinds the short-lived WearableListenerService.
 */
object WatchTunnelRouter {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun dispatchChannel(context: Context, channel: ChannelClient.Channel) {
        val appCtx = context.applicationContext
        val path = channel.path
        when {
            path.startsWith(PortalPaths.CHANNEL_SOCKS) -> {
                scope.launch { handleSocksChannel(appCtx, channel) }
            }
            path.startsWith(PortalPaths.CHANNEL_BENCH_BURST) -> {
                scope.launch { handleBurstDiagnostic(appCtx, channel) }
            }
            path.startsWith(PortalPaths.CHANNEL_BENCH_ECHO) -> {
                scope.launch { handleEchoDiagnostic(appCtx, channel) }
            }
        }
    }

    private suspend fun handleSocksChannel(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        PortalHoldService.onTunnelOpened(context)
        var remoteSocket: Socket? = null
        try {
            val chIn = client.getInputStream(channel).await()
            val chOut = client.getOutputStream(channel).await()

            val target = try {
                ChannelHeaderCodec.readRequest(chIn)
            } catch (_: EOFException) {
                // Pre-warmed pooled channel closed unused — normal
                return
            }

            val wifiNet = PortalHoldService.activeWifiNetwork
            if (wifiNet == null) {
                ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_NETWORK_UNREACHABLE)
                PortalLogger.warn("SOCKS ${target.hostForLogging()}:${target.port}: Wi-Fi not held")
                return
            }

            val socket = try {
                val inetAddr = when (target) {
                    is TargetAddress.Ipv4 -> target.toInetAddress()
                    is TargetAddress.Ipv6 -> target.toInetAddress()
                    is TargetAddress.Domain -> {
                        val addrs = wifiNet.getAllByName(target.host)
                        if (addrs.isEmpty()) throw UnknownHostException(target.host)
                        addrs.firstOrNull { it.address.size == 4 } ?: addrs.first()
                    }
                }
                wifiNet.socketFactory.createSocket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(inetAddr, target.port), 10_000)
                }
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
            ChannelHeaderCodec.writeResponse(chOut, ChannelHeaderCodec.REPLY_SUCCEEDED)

            val downJob = scope.launch {
                try {
                    copyLoop(socket.getInputStream(), chOut)
                } catch (_: IOException) {
                    // Closed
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
            runCatching { remoteSocket?.close() }
            runCatching { client.close(channel).await() }
            PortalHoldService.onTunnelClosed()
        }
    }

    private suspend fun handleBurstDiagnostic(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        try {
            val chIn = client.getInputStream(channel).await()
            val chOut = client.getOutputStream(channel).await()
            val b = chIn.read()
            if (b != -1) {
                chOut.write(b)
                chOut.flush()
            }
        } catch (_: Exception) {
            // Ignore diagnostic disconnects
        } finally {
            runCatching { client.close(channel).await() }
        }
    }

    private suspend fun handleEchoDiagnostic(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        try {
            val chIn = client.getInputStream(channel).await()
            val chOut = client.getOutputStream(channel).await()
            copyLoop(chIn, chOut)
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
