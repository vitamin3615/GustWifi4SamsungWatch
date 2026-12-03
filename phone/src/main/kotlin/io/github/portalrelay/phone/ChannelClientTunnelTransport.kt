package io.github.portalrelay.phone

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Wearable
import io.github.portalrelay.protocol.PooledChannelTunnelTransport
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.RawChannel
import io.github.portalrelay.protocol.TargetAddress
import io.github.portalrelay.protocol.TunnelStream
import io.github.portalrelay.protocol.TunnelTransport
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Pooled Wearable Data Layer transport: pre-warms up to 4 idle ChannelClient streams
 * to eliminate Bluetooth channel-open latency on multi-resource captive portal pages.
 */
class ChannelClientTunnelTransport(
    context: Context,
    watchNodeId: String,
    poolSize: Int = 4,
) : TunnelTransport {

    private val channelClient = Wearable.getChannelClient(context.applicationContext)
    private val seq = AtomicLong(0)

    private val delegate = PooledChannelTunnelTransport(
        opener = {
            val path = "${PortalPaths.CHANNEL_SOCKS}/${seq.incrementAndGet()}"
            val channel = Tasks.await(channelClient.openChannel(watchNodeId, path), 10, TimeUnit.SECONDS)
            try {
                val out = Tasks.await(channelClient.getOutputStream(channel), 10, TimeUnit.SECONDS)
                val input = Tasks.await(channelClient.getInputStream(channel), 10, TimeUnit.SECONDS)
                object : RawChannel {
                    override val input: InputStream = input
                    override val output: OutputStream = out
                    override fun close() {
                        runCatching { input.close() }
                        runCatching { out.close() }
                        runCatching { channelClient.close(channel) }
                    }
                }
            } catch (e: Exception) {
                runCatching { channelClient.close(channel) }
                throw e
            }
        },
        poolSize = poolSize,
    )

    override fun openStream(target: TargetAddress): TunnelStream = delegate.openStream(target)

    override fun close() = delegate.close()
}
