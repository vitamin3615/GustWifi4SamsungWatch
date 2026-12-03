package io.github.portalrelay.protocol

import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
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
 * Pre-warmed idle channel pool implementing [TunnelTransport], with bounded handshake
 * deadline enforcement so stalled Watch DNS/Bluetooth responses cannot pin Phone threads.
 */
class PooledChannelTunnelTransport(
    private val opener: RawChannelOpener,
    private val poolSize: Int = 4,
    private val maxIdleAgeMs: Long = 45_000L,
    private val handshakeTimeoutMs: Long = 15_000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : TunnelTransport {

    private data class PooledEntry(val channel: RawChannel, val openedAtMs: Long)

    private val closed = AtomicBoolean(false)
    private val idle = ArrayBlockingQueue<PooledEntry>(poolSize.coerceAtLeast(1))
    private val refillPool: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "portalrelay-channel-pool").apply { isDaemon = true }
    }
    private val timeoutScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "portalrelay-handshake-timer").apply { isDaemon = true }
    }

    init {
        require(poolSize >= 1) { "poolSize must be >= 1" }
        require(handshakeTimeoutMs >= 100L) { "handshakeTimeoutMs must be >= 100" }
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

        // Watchdog closes the underlying channel if the remote watch stalls during handshake,
        // unblocking readResponse() cleanly.
        val watchdog = runCatching {
            timeoutScheduler.schedule({ runCatching { channel.close() } }, handshakeTimeoutMs, TimeUnit.MILLISECONDS)
        }.getOrNull()

        return try {
            ChannelHeaderCodec.writeRequest(channel.output, target)
            val replyCode = ChannelHeaderCodec.readResponse(channel.input)
            watchdog?.cancel(false)
            if (replyCode != ChannelHeaderCodec.REPLY_SUCCEEDED) {
                runCatching { channel.close() }
                throw TunnelConnectException(
                    replyCode,
                    "Watch rejected connection (code=$replyCode)",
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
            watchdog?.cancel(false)
            throw e
        } catch (e: Exception) {
            watchdog?.cancel(false)
            runCatching { channel.close() }
            throw TunnelConnectException(
                ChannelHeaderCodec.REPLY_HOST_UNREACHABLE,
                "Tunnel handshake failed: ${e.javaClass.simpleName}",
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
            runCatching { entry.channel.close() }
        }
        return try {
            opener.openRawChannel()
        } catch (e: Exception) {
            throw TunnelConnectException(
                ChannelHeaderCodec.REPLY_HOST_UNREACHABLE,
                "Failed opening watch channel: ${e.javaClass.simpleName}",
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
        timeoutScheduler.shutdownNow()
        while (true) {
            val entry = idle.poll() ?: break
            runCatching { entry.channel.close() }
        }
    }
}
