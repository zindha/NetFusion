package com.dzynova.netfusion.vpn

import java.net.Inet4Address
import java.net.InetAddress

/** TCP flag bits used by the user-space relay. */
object TcpFlags {
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10
    const val URG = 0x20
}

data class Ipv4Header(
    val source: Int,
    val destination: Int,
    val protocol: Int,
    val identification: Int,
    val flagsAndFragmentOffset: Int,
    val ttl: Int,
    val headerLength: Int,
) {
    val moreFragments: Boolean get() = (flagsAndFragmentOffset and 0x2000) != 0
    val fragmentOffset: Int get() = flagsAndFragmentOffset and 0x1FFF
}

data class TcpSegment(
    val sourcePort: Int,
    val destinationPort: Int,
    val sequence: Long,
    val acknowledgement: Long,
    val flags: Int,
    val window: Int,
    val mss: Int?,
    val payload: ByteArray,
) {
    val hasFin: Boolean get() = (flags and TcpFlags.FIN) != 0
    val hasSyn: Boolean get() = (flags and TcpFlags.SYN) != 0
    val hasRst: Boolean get() = (flags and TcpFlags.RST) != 0
    val hasAck: Boolean get() = (flags and TcpFlags.ACK) != 0
}

data class UdpDatagram(
    val sourcePort: Int,
    val destinationPort: Int,
    val payload: ByteArray,
)

/** IPv4 packet parsing and building, including TCP/UDP checksums, for the local tunnel. */
object IpPacket {

    const val PROTOCOL_TCP = 6
    const val PROTOCOL_UDP = 17
    const val PROTOCOL_ICMP = 1

    fun parseIpv4(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Ipv4Header? {
        if (length < 20 || offset < 0 || offset + length > data.size) return null
        val version = (data[offset].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihl = (data[offset].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return null
        val totalLength = readU16(data, offset + 2)
        if (totalLength < ihl || totalLength > length) return null
        return Ipv4Header(
            source = readU32Int(data, offset + 12),
            destination = readU32Int(data, offset + 16),
            protocol = data[offset + 9].toInt() and 0xFF,
            identification = readU16(data, offset + 4),
            flagsAndFragmentOffset = readU16(data, offset + 6),
            ttl = data[offset + 8].toInt() and 0xFF,
            headerLength = ihl,
        )
    }

    fun buildIpv4(
        source: Int,
        destination: Int,
        protocol: Int,
        identification: Int,
        payload: ByteArray,
        payloadLength: Int = payload.size,
        ttl: Int = 64,
    ): ByteArray {
        val total = 20 + payloadLength
        val packet = ByteArray(total)
        packet[0] = 0x45
        packet[1] = 0
        writeU16(packet, 2, total)
        writeU16(packet, 4, identification and 0xFFFF)
        // Don't-fragment flag. Fragmentation is not reassembled by the relay.
        writeU16(packet, 6, 0x4000)
        packet[8] = ttl.toByte()
        packet[9] = protocol.toByte()
        writeU16(packet, 10, 0)
        writeU32Int(packet, 12, source)
        writeU32Int(packet, 16, destination)
        writeU16(packet, 10, checksum(packet, 0, 20, 0))
        System.arraycopy(payload, 0, packet, 20, payloadLength)
        return packet
    }

    fun parseTcp(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): TcpSegment? {
        val ip = parseIpv4(data, offset, length) ?: return null
        if (ip.protocol != PROTOCOL_TCP) return null
        val totalLength = readU16(data, offset + 2)
        val start = offset + ip.headerLength
        val tcpLength = totalLength - ip.headerLength
        if (tcpLength < 20) return null
        val dataOffset = ((data[start + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset < 20 || dataOffset > tcpLength) return null
        val payloadStart = start + dataOffset
        val payloadLength = tcpLength - dataOffset
        var mss: Int? = null
        var option = start + 20
        val optionsEnd = start + dataOffset
        while (option < optionsEnd) {
            val kind = data[option].toInt() and 0xFF
            if (kind == 0) break
            if (kind == 1) {
                option++
                continue
            }
            if (option + 1 >= optionsEnd) break
            val optionLength = data[option + 1].toInt() and 0xFF
            if (optionLength < 2 || option + optionLength > optionsEnd) break
            if (kind == 2 && optionLength == 4) {
                mss = readU16(data, option + 2)
            }
            option += optionLength
        }
        return TcpSegment(
            sourcePort = readU16(data, start),
            destinationPort = readU16(data, start + 2),
            sequence = readU32(data, start + 4),
            acknowledgement = readU32(data, start + 8),
            flags = data[start + 13].toInt() and 0xFF,
            window = readU16(data, start + 14),
            mss = mss,
            payload = data.copyOfRange(payloadStart, payloadStart + payloadLength),
        )
    }

    fun buildTcp(
        source: Int,
        destination: Int,
        sourcePort: Int,
        destinationPort: Int,
        sequence: Long,
        acknowledgement: Long,
        flags: Int,
        window: Int,
        payload: ByteArray,
        identification: Int,
        mss: Int? = null,
    ): ByteArray {
        val options = if ((flags and TcpFlags.SYN) != 0 && mss != null) {
            byteArrayOf(2, 4, ((mss ushr 8) and 0xFF).toByte(), (mss and 0xFF).toByte())
        } else {
            ByteArray(0)
        }
        val tcpHeaderLength = 20 + options.size
        val tcpLength = tcpHeaderLength + payload.size
        val segment = ByteArray(tcpLength)
        writeU16(segment, 0, sourcePort)
        writeU16(segment, 2, destinationPort)
        writeU32(segment, 4, sequence)
        writeU32(segment, 8, acknowledgement)
        segment[12] = (((tcpHeaderLength / 4) shl 4) and 0xF0).toByte()
        segment[13] = (flags and 0xFF).toByte()
        writeU16(segment, 14, window.coerceIn(0, 0xFFFF))
        writeU16(segment, 16, 0)
        writeU16(segment, 18, 0)
        System.arraycopy(options, 0, segment, 20, options.size)
        System.arraycopy(payload, 0, segment, tcpHeaderLength, payload.size)
        val tcpChecksum = transportChecksum(
            source, destination, PROTOCOL_TCP, segment, 0, tcpLength,
        )
        writeU16(segment, 16, tcpChecksum)
        return buildIpv4(source, destination, PROTOCOL_TCP, identification, segment, tcpLength)
    }

    fun parseUdp(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): UdpDatagram? {
        val ip = parseIpv4(data, offset, length) ?: return null
        if (ip.protocol != PROTOCOL_UDP) return null
        val totalLength = readU16(data, offset + 2)
        val start = offset + ip.headerLength
        val udpLength = totalLength - ip.headerLength
        if (udpLength < 8) return null
        val declaredLength = readU16(data, start + 4)
        if (declaredLength < 8 || declaredLength > udpLength) return null
        val payloadLength = declaredLength - 8
        return UdpDatagram(
            sourcePort = readU16(data, start),
            destinationPort = readU16(data, start + 2),
            payload = data.copyOfRange(start + 8, start + 8 + payloadLength),
        )
    }

    fun buildUdp(
        source: Int,
        destination: Int,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray,
        identification: Int,
    ): ByteArray {
        val udpLength = 8 + payload.size
        val datagram = ByteArray(udpLength)
        writeU16(datagram, 0, sourcePort)
        writeU16(datagram, 2, destinationPort)
        writeU16(datagram, 4, udpLength)
        writeU16(datagram, 6, 0)
        System.arraycopy(payload, 0, datagram, 8, payload.size)
        var sum = transportChecksum(source, destination, PROTOCOL_UDP, datagram, 0, udpLength)
        if (sum == 0) sum = 0xFFFF
        writeU16(datagram, 6, sum)
        return buildIpv4(source, destination, PROTOCOL_UDP, identification, datagram, udpLength)
    }

    private fun transportChecksum(
        source: Int,
        destination: Int,
        protocol: Int,
        segment: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val pseudo = ByteArray(12 + length)
        writeU32Int(pseudo, 0, source)
        writeU32Int(pseudo, 4, destination)
        pseudo[8] = 0
        pseudo[9] = protocol.toByte()
        writeU16(pseudo, 10, length)
        System.arraycopy(segment, offset, pseudo, 12, length)
        return checksum(pseudo, 0, pseudo.size, 0)
    }

    fun checksum(data: ByteArray, offset: Int, length: Int, initial: Int): Int {
        var sum = initial
        var index = offset
        val end = offset + length
        while (index + 1 < end) {
            sum += readU16(data, index)
            index += 2
        }
        if (index < end) {
            sum += (data[index].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    fun readU16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    fun readU32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    fun readU32Int(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    fun writeU16(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 1] = (value and 0xFF).toByte()
    }

    fun writeU32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    fun writeU32Int(data: ByteArray, offset: Int, value: Int) {
        data[offset] = ((value ushr 24) and 0xFF).toByte()
        data[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        data[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        data[offset + 3] = (value and 0xFF).toByte()
    }

    fun ipv4(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    fun toInet4(value: Int): Inet4Address =
        InetAddress.getByAddress(ipv4(value)) as Inet4Address

    fun inet4ToInt(address: InetAddress): Int {
        val bytes = address.address
        require(bytes.size == 4) { "Expected an IPv4 address" }
        return readU32Int(bytes, 0)
    }

    fun addressOf(text: String): Int = inet4ToInt(InetAddress.getByName(text))
}

/**
 * Captures IPv6 packets and immediately answers them with ICMPv6 Destination Unreachable
 * (administratively prohibited), so apps fall back to IPv4 instead of timing out on a
 * tunnel that only relays IPv4.
 */
object Ipv6Reject {
    private const val HEADER_LENGTH = 40
    private const val ICMPV6_NEXT_HEADER = 58
    private const val MAX_ORIGINAL_BYTES = 1500 - HEADER_LENGTH - 8

    fun unreachable(packet: ByteArray, offset: Int = 0, length: Int = packet.size - offset): ByteArray? {
        if (length < HEADER_LENGTH || offset < 0 || offset + length > packet.size) return null
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 6) return null
        val payloadLength = IpPacket.readU16(packet, offset + 4)
        val nextHeader = packet[offset + 6].toInt() and 0xFF
        if (nextHeader == ICMPV6_NEXT_HEADER) return null
        val originalLength = (HEADER_LENGTH + payloadLength).coerceAtMost(length)
        val quotedLength = (originalLength - HEADER_LENGTH).coerceAtMost(MAX_ORIGINAL_BYTES)
        val icmpLength = 8 + quotedLength
        val icmp = ByteArray(icmpLength)
        icmp[0] = 1 // Destination Unreachable
        icmp[1] = 1 // Communication with destination administratively prohibited
        System.arraycopy(packet, offset + HEADER_LENGTH, icmp, 8, quotedLength)

        val source = packet.copyOfRange(offset + 8, offset + 24)
        val destination = packet.copyOfRange(offset + 24, offset + 40)
        val pseudo = ByteArray(40 + icmpLength)
        System.arraycopy(destination, 0, pseudo, 0, 16)
        System.arraycopy(source, 0, pseudo, 16, 16)
        IpPacket.writeU32(pseudo, 32, icmpLength.toLong())
        pseudo[39] = ICMPV6_NEXT_HEADER.toByte()
        System.arraycopy(icmp, 0, pseudo, 40, icmpLength)
        val checksum = IpPacket.checksum(pseudo, 0, pseudo.size, 0)
        IpPacket.writeU16(icmp, 2, checksum)

        val reply = ByteArray(HEADER_LENGTH + icmpLength)
        reply[0] = 0x60
        IpPacket.writeU16(reply, 4, icmpLength)
        reply[6] = ICMPV6_NEXT_HEADER.toByte()
        reply[7] = 64
        System.arraycopy(destination, 0, reply, 8, 16)
        System.arraycopy(source, 0, reply, 24, 16)
        System.arraycopy(icmp, 0, reply, HEADER_LENGTH, icmpLength)
        return reply
    }
}
