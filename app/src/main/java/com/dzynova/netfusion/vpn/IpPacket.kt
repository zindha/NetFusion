package com.dzynova.netfusion.vpn

import java.net.Inet4Address
import java.net.Inet6Address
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

data class IpHeader(
    val source: InetAddress,
    val destination: InetAddress,
    val protocol: Int,
    val start: Int,
    val transportLength: Int,
)

/** Dual-stack TCP/UDP packet codec for the local tunnel. */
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
        val flagsAndFragmentOffset = readU16(data, offset + 6)
        val fragmented = (flagsAndFragmentOffset and 0x3FFF) != 0
        // Fragments declare the full datagram length but arrive truncated.
        val effectiveLength = if (fragmented) length else totalLength
        if (effectiveLength < ihl || effectiveLength > length) return null
        return Ipv4Header(
            source = readU32Int(data, offset + 12),
            destination = readU32Int(data, offset + 16),
            protocol = data[offset + 9].toInt() and 0xFF,
            identification = readU16(data, offset + 4),
            flagsAndFragmentOffset = flagsAndFragmentOffset,
            ttl = data[offset + 8].toInt() and 0xFF,
            headerLength = ihl,
        )
    }

    fun parseIp(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): IpHeader? {
        if (offset < 0 || length < 20 || offset > data.size - length) return null
        if ((data[offset].toInt() ushr 4) != 6) {
            val ip = parseIpv4(data, offset, length) ?: return null
            if (ip.moreFragments || ip.fragmentOffset != 0) return null
            return IpHeader(toInet4(ip.source), toInet4(ip.destination), ip.protocol,
                offset + ip.headerLength, readU16(data, offset + 2) - ip.headerLength)
        }
        if (length < 40) return null
        var size = readU16(data, offset + 4)
        var protocol = data[offset + 6].toInt() and 0xff
        val baseEnd = offset + 40
        var start = baseEnd
        if (size > length - 40) return null
        // At most one Hop-by-Hop header first, then one Destination Options header.
        var destinationSeen = false
        while ((protocol == 0 && start == baseEnd) || (protocol == 60 && !destinationSeen)) {
            destinationSeen = protocol == 60
            if (size < 8) return null
            val bytes = ((data[start + 1].toInt() and 0xff) + 1) * 8
            if (bytes > size || !skippableOptions(data, start + 2, start + bytes)) return null
            protocol = data[start].toInt() and 0xff
            start += bytes
            size -= bytes
        }
        when (protocol) {
            PROTOCOL_TCP -> if (size < 20) return null
            PROTOCOL_UDP -> if (size < 8 || readU16(data, start + 4) != size || readU16(data, start + 6) == 0) return null
            else -> return null
        }
        if (transportChecksum(data, start, size, protocol, true, baseEnd) != 0) return null
        // getByAddress normalizes IPv4-mapped addresses to Inet4Address. Never relay those as IPv6.
        val source = InetAddress.getByAddress(data.copyOfRange(offset + 8, offset + 24)) as? Inet6Address ?: return null
        val destination = InetAddress.getByAddress(data.copyOfRange(offset + 24, baseEnd)) as? Inet6Address ?: return null
        if (source.isAnyLocalAddress || source.isMulticastAddress || destination.isAnyLocalAddress ||
            destination.isMulticastAddress || destination.isLinkLocalAddress) return null
        return IpHeader(source, destination, protocol, start, size)
    }

    private fun skippableOptions(data: ByteArray, start: Int, end: Int): Boolean {
        var pos = start
        while (pos < end) {
            val type = data[pos++].toInt() and 0xff
            if (type == 0) continue // Pad1
            if (type >= 64 || pos == end) return false // Only action bits 00 allow skipping.
            val length = data[pos++].toInt() and 0xff
            if (length > end - pos) return false
            if (type == 1) { // PadN must contain zeroes.
                for (i in pos until pos + length) if (data[i].toInt() != 0) return false
            }
            pos += length
        }
        return true
    }

    private fun allocatePacket(
        source: InetAddress, destination: InetAddress, protocol: Int, identification: Int, size: Int,
    ): ByteArray {
        if (source is Inet4Address) {
            return allocateIpv4(inet4ToInt(source), inet4ToInt(destination), protocol, identification, size)
        }
        require(destination is Inet6Address && size <= 65535)
        val packet = ByteArray(40 + size)
        packet[0] = 0x60
        writeU16(packet, 4, size)
        packet[6] = protocol.toByte()
        packet[7] = 64
        source.address.copyInto(packet, 8)
        destination.address.copyInto(packet, 24)
        return packet
    }

    private fun allocateIpv4(
        source: Int,
        destination: Int,
        protocol: Int,
        identification: Int,
        payloadLength: Int,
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
        return packet
    }

    fun parseTcp(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): TcpSegment? {
        return parseTcp(data, parseIp(data, offset, length) ?: return null)
    }

    internal fun parseTcp(data: ByteArray, ip: IpHeader): TcpSegment? {
        if (ip.protocol != PROTOCOL_TCP) return null
        val start = ip.start
        val tcpLength = ip.transportLength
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
        source: Int, destination: Int, sourcePort: Int, destinationPort: Int, sequence: Long,
        acknowledgement: Long, flags: Int, window: Int, payload: ByteArray, identification: Int, mss: Int? = null,
    ) = buildTcp(toInet4(source), toInet4(destination), sourcePort, destinationPort, sequence,
        acknowledgement, flags, window, payload, identification, mss)

    fun buildTcp(
        source: InetAddress,
        destination: InetAddress,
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
        val synMss = mss?.takeIf { (flags and TcpFlags.SYN) != 0 }
        val tcpHeaderLength = if (synMss == null) 20 else 24
        val tcpLength = tcpHeaderLength + payload.size
        val packet = allocatePacket(source, destination, PROTOCOL_TCP, identification, tcpLength)
        val start = packet.size - tcpLength
        writeU16(packet, start, sourcePort)
        writeU16(packet, start + 2, destinationPort)
        writeU32(packet, start + 4, sequence)
        writeU32(packet, start + 8, acknowledgement)
        packet[start + 12] = ((tcpHeaderLength / 4) shl 4).toByte()
        packet[start + 13] = flags.toByte()
        writeU16(packet, start + 14, window.coerceIn(0, 0xFFFF))
        if (synMss != null) {
            packet[start + 20] = 2
            packet[start + 21] = 4
            writeU16(packet, start + 22, synMss)
        }
        System.arraycopy(payload, 0, packet, start + tcpHeaderLength, payload.size)
        writeU16(packet, start + 16, transportChecksum(packet, start, tcpLength, PROTOCOL_TCP, source is Inet6Address))
        return packet
    }

    fun parseUdp(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): UdpDatagram? {
        return parseUdp(data, parseIp(data, offset, length) ?: return null)
    }

    internal fun parseUdp(data: ByteArray, ip: IpHeader): UdpDatagram? {
        if (ip.protocol != PROTOCOL_UDP) return null
        val start = ip.start
        val udpLength = ip.transportLength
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
        source: Int, destination: Int, sourcePort: Int, destinationPort: Int, payload: ByteArray,
        identification: Int, payloadLength: Int = payload.size,
    ) = buildUdp(toInet4(source), toInet4(destination), sourcePort, destinationPort, payload, identification, payloadLength)

    fun buildUdp(
        source: InetAddress,
        destination: InetAddress,
        sourcePort: Int,
        destinationPort: Int,
        payload: ByteArray,
        identification: Int,
        payloadLength: Int = payload.size,
    ): ByteArray {
        require(payloadLength in 0..payload.size)
        val udpLength = 8 + payloadLength
        val packet = allocatePacket(source, destination, PROTOCOL_UDP, identification, udpLength)
        val start = packet.size - udpLength
        writeU16(packet, start, sourcePort)
        writeU16(packet, start + 2, destinationPort)
        writeU16(packet, start + 4, udpLength)
        System.arraycopy(payload, 0, packet, start + 8, payloadLength)
        var sum = transportChecksum(packet, start, udpLength, PROTOCOL_UDP, source is Inet6Address)
        if (sum == 0) sum = 0xFFFF
        writeU16(packet, start + 6, sum)
        return packet
    }

    /**
     * Splits one IPv4 UDP packet into tunnel-sized fragments. The caller owns the
     * input; fragments share no bytes with it. Only for IPv4 UDP, since TCP and
     * IPv6 replies are capped below the MTU by the relay.
     */
    fun fragmentUdp(packet: ByteArray, mtu: Int = VpnConstants.MTU): List<ByteArray> {
        require(packet.size >= 28 && (packet[0].toInt() ushr 4) == 4 && packet[9].toInt() == PROTOCOL_UDP)
        if (packet.size <= mtu) return listOf(packet.copyOf())
        // Fragment payload boundaries are multiples of eight from the data start.
        // The UDP header belongs to the first fragment's data, like real IPv4.
        val dataStart = 20
        val chunk = (mtu - 20) - ((mtu - 20) % 8)
        val data = packet.copyOfRange(dataStart, packet.size)
        val fragments = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + chunk, data.size)
            val out = ByteArray(20 + (end - offset))
            packet.copyInto(out, 0, 0, 20)
            data.copyInto(out, 20, offset, end)
            writeU16(out, 2, out.size)
            writeU16(out, 4, readU16(packet, 4))
            writeU16(out, 6, (if (end < data.size) 0x2000 else 0) or (offset / 8))
            out[8] = packet[8]
            writeU16(out, 10, 0)
            writeU16(out, 10, checksum(out, 0, 20, 0))
            fragments.add(out)
            offset = end
        }
        return fragments
    }

    private fun transportChecksum(
        segment: ByteArray,
        offset: Int,
        length: Int,
        protocol: Int,
        ipv6: Boolean,
        addressEnd: Int = offset,
    ): Int {
        // Extension headers lie between the addresses and transport, outside the checksum.
        var initial = protocol + length
        var pos = addressEnd - if (ipv6) 32 else 8
        while (pos < addressEnd) {
            initial += readU16(segment, pos)
            pos += 2
        }
        return checksum(segment, offset, length, initial)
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

/** Signal an unavailable policy-approved route, quoting the invoking packet (RFC 4443). */
object Ipv6Reject {
    private const val HEADER_LENGTH = 40
    private const val ICMPV6_NEXT_HEADER = 58
    private const val MAX_ORIGINAL_BYTES = 1280 - HEADER_LENGTH - 8

    fun unreachable(packet: ByteArray, offset: Int = 0, length: Int = packet.size - offset): ByteArray? {
        if (length < HEADER_LENGTH || offset < 0 || offset + length > packet.size) return null
        if (((packet[offset].toInt() ushr 4) and 0x0F) != 6) return null
        val payloadLength = IpPacket.readU16(packet, offset + 4)
        val nextHeader = packet[offset + 6].toInt() and 0xFF
        if (nextHeader == ICMPV6_NEXT_HEADER) return null
        val originalLength = (HEADER_LENGTH + payloadLength).coerceAtMost(length)
        val quotedLength = originalLength.coerceAtMost(MAX_ORIGINAL_BYTES)
        val icmpLength = 8 + quotedLength
        val icmp = ByteArray(icmpLength)
        icmp[0] = 1 // Destination Unreachable
        icmp[1] = 1 // Communication with destination administratively prohibited
        System.arraycopy(packet, offset, icmp, 8, quotedLength)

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
