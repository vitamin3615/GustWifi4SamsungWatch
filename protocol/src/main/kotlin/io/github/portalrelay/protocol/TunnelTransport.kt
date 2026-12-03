package io.github.portalrelay.protocol

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * Bidirectional byte stream connected through the Watch's captive Wi-Fi interface.
 */
interface TunnelStream : Closeable {
    val input: InputStream
    val output: OutputStream
}

/**
 * Exception raised when the remote watch cannot establish the outbound TCP socket.
 * Carries an RFC 1928 SOCKS5 reply code so Socks5Server fails closed cleanly.
 */
class TunnelConnectException(
    val socksReplyCode: Byte,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Two-method transport seam between the Phone's SOCKS5 server and the Watch link.
 * Swapping 1-channel-per-socket -> pre-warmed channel pool -> yamux-style mux
 * happens entirely behind this interface without touching SOCKS5 logic.
 */
interface TunnelTransport : Closeable {
    @Throws(TunnelConnectException::class)
    fun openStream(target: TargetAddress): TunnelStream
}
