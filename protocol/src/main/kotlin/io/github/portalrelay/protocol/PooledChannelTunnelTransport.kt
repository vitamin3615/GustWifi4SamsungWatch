package io.github.portalrelay.protocol

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Raw pre-opened bidirectional byte channel (before the target address header has been sent).
 */
interface RawChannel : Closeable {
    val input: java.io.InputStream
    val output: java.io.OutputStream
}

/**
 * Factory for opening a fresh [RawChannel] to the remote Watch endpoint.
 */
fun interface RawChannelOpener {
    fun openRawChannel(): RawChannel
}

/**
 * Pre-warmed idle channel pool implementing [TunnelTransport].
 *
 * Phase 0 Galaxy Watch 9 benchmarks showed Google Play Services serializes concurrent
 * ChannelClient opens (~63 ms/channel, p95 ~1.5s under a 25-channel burst). Keeping a small
 * pool of [poolSize] pre-opened channels (default 4) eliminates open latency on the critical
 * path while preserving GMS per-channel flow control and zero custom framing complexity.
 */
class PooledChannelTunnelTransport(
    private val opener: RawChannelOpener,
    private val poolSize: Int = 4,
    private val maxIdleAgeMs: Long = 45_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : TunnelTransport {

    private data class PooledEntry(val channel: RawChannel, val openedAtMs: Long)

    private val closed = AtomicBoolean(false)
    private val idle = ArrayBlockingQueue<PooledEntry>(poolSize.coerceAtLeast(1))
    private val refillPool: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "portalrelay-channel-pool").apply { isDaemon = true }
    }

    init {
        require(poolSize >= 1) { "poolSize must be >= 1" }
        scheduleRefill()
    }

    override fun openStream(target: TargetAddress): TunnelStream {
        if (closed.get()) {
            throw TunnelConnectException(
                ChannelHeaderCodec.REPLY_GENERAL_FAILURE,
                "Transport is closed",
            )
        }

        val channel = acquireChannel()
        scheduleRefill()

        return try {
            ChannelHeaderCodec.writeRequest(channel.output, target)
            val replyCode = ChannelHeaderCodec.readResponse(channel.input)
            if (replyCode != ChannelHeaderCodec.REPLY_SUCCEEDED) {
                runCatching { channel.close() }
                throw TunnelConnectException(
                    replyCode,
                    "Watch failed connecting ${target.hostForLogging()}:${target.port} (code=$replyCode)",
                )
            }
            object : TunnelStream {
                override val input = channel.input
                override val output = channel.output
                override fun close() {
                    runCatching { channel.close() }
                }
            }
        } catch (e: TunnelConnectException) {
            throw e
        } catch (e: Exception) {
            runCatching { channel.close() }
            throw TunnelConnectException(
                ChannelHeaderCodec.REPLY_HOST_UNREACHABLE,
                "Tunnel handshake failed: ${e.message}",
                e,
            )
        }
    }

    private fun acquireChannel(): RawChannel {
        val now = clockMs()
        while (true) {
            val entry = idle.poll() ?: break
            if (now - entry.openedAtMs <= maxIdleAgeMs) {
                return entry.channel
            }
            // Discard stale idle channel
            runCatching { entry.channel.close() }
        }
        return try {
            opener.openRawChannel()
        } catch (e: Exception) {
            throw TunnelConnectException(
                ChannelHeaderCodec.REPLY_HOST_UNREACHABLE,
                "Failed opening watch channel: ${e.message}",
                e,
            )
        }
    }

    private fun scheduleRefill() {
        if (closed.get()) return
        runCatching {
            refillPool.execute {
                while (!closed.get() && idle.size < poolSize) {
                    val ch = try {
                        opener.openRawChannel()
                    } catch (_: Exception) {
                        // Stop refilling on error; next openStream will retry directly
                        break
                    }
                    if (closed.get() || !idle.offer(PooledEntry(ch, clockMs()))) {
                        runCatching { ch.close() }
                        break
                    }
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        refillPool.shutdownNow()
        while (true) {
            val entry = idle.poll() ?: break
            runCatching { entry.channel.close() }
        }
    }
}
