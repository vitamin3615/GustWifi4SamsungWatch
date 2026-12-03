package io.github.portalrelay.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Wire codec for the PortalRelay tunnel stream header sent over a Wearable ChannelClient stream.
 *
 * Request (Phone -> Watch):
 *   [version: 1 byte (0x01)]
 *   [atyp: 1 byte (0x01=IPv4, 0x03=Domain, 0x04=IPv6)]
 *   [address: 4 bytes | (1-byte len + UTF-8 bytes) | 16 bytes]
 *   [port: 2 bytes unsigned big-endian]
 *
 * Response (Watch -> Phone):
 *   [version: 1 byte (0x01)]
 *   [replyCode: 1 byte (RFC 1928 reply code: 0x00=succeeded, 0x04=host unreachable, 0x05=refused, etc.)]
 */
object ChannelHeaderCodec {
    const val VERSION: Byte = 0x01
    const val ATYP_IPV4: Byte = 0x01
    const val ATYP_DOMAIN: Byte = 0x03
    const val ATYP_IPV6: Byte = 0x04

    const val REPLY_SUCCEEDED: Byte = 0x00
    const val REPLY_GENERAL_FAILURE: Byte = 0x01
    const val REPLY_NETWORK_UNREACHABLE: Byte = 0x03
    const val REPLY_HOST_UNREACHABLE: Byte = 0x04
    const val REPLY_CONNECTION_REFUSED: Byte = 0x05
    const val REPLY_COMMAND_NOT_SUPPORTED: Byte = 0x07
    const val REPLY_ADDRESS_TYPE_NOT_SUPPORTED: Byte = 0x08

    fun writeRequest(out: OutputStream, target: TargetAddress) {
        val dos = DataOutputStream(out)
        dos.writeByte(VERSION.toInt())
        when (target) {
            is TargetAddress.Ipv4 -> {
                dos.writeByte(ATYP_IPV4.toInt())
                dos.write(target.address)
            }
            is TargetAddress.Domain -> {
                val hostBytes = target.host.toByteArray(Charsets.UTF_8)
                require(hostBytes.size in 1..255) { "Invalid domain byte length: ${hostBytes.size}" }
                dos.writeByte(ATYP_DOMAIN.toInt())
                dos.writeByte(hostBytes.size)
                dos.write(hostBytes)
            }
            is TargetAddress.Ipv6 -> {
                dos.writeByte(ATYP_IPV6.toInt())
                dos.write(target.address)
            }
        }
        dos.writeShort(target.port)
        dos.flush()
    }

    fun readRequest(input: InputStream): TargetAddress {
        val dis = DataInputStream(input)
        val version = dis.readByte()
        if (version != VERSION) {
            throw IllegalArgumentException("Unsupported tunnel header version: $version")
        }
        val atyp = dis.readByte()
        return when (atyp) {
            ATYP_IPV4 -> {
                val addr = ByteArray(4)
                dis.readFully(addr)
                val port = dis.readUnsignedShort()
                TargetAddress.Ipv4(addr, port)
            }
            ATYP_DOMAIN -> {
                val len = dis.readUnsignedByte()
                if (len == 0) throw IllegalArgumentException("Empty domain name in tunnel header")
                val hostBytes = ByteArray(len)
                dis.readFully(hostBytes)
                val port = dis.readUnsignedShort()
                TargetAddress.Domain(String(hostBytes, Charsets.UTF_8), port)
            }
            ATYP_IPV6 -> {
                val addr = ByteArray(16)
                dis.readFully(addr)
                val port = dis.readUnsignedShort()
                TargetAddress.Ipv6(addr, port)
            }
            else -> throw IllegalArgumentException("Unsupported address type: $atyp")
        }
    }

    fun writeResponse(out: OutputStream, replyCode: Byte) {
        out.write(byteArrayOf(VERSION, replyCode))
        out.flush()
    }

    fun readResponse(input: InputStream): Byte {
        val version = input.read()
        if (version == -1) throw EOFException("Stream closed before response version")
        if (version.toByte() != VERSION) {
            throw IllegalArgumentException("Unsupported tunnel response version: $version")
        }
        val code = input.read()
        if (code == -1) throw EOFException("Stream closed before response status")
        return code.toByte()
    }
}
