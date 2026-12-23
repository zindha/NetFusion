package com.dzynova.netfusion.vpn

/**
 * Reassembles fragmented IPv4 UDP datagrams before flow demultiplexing.
 *
 * Fragmented IPv4 datagrams arrive as multiple tunnel packets. Only the first
 * fragment carries the UDP header; the rest are opaque payload slices. This
 * collector buffers fragments until a complete datagram can be rebuilt and
 * delivered once. Fragments expire to bound memory, and a datagram that never
 * completes is dropped after the timeout instead of growing forever.
 *
 * TCP and unfragmented UDP never enter this path. Non-first fragments (offset
 * > 0) without a matching buffer are dropped, matching kernel reassembly
 * behavior for fragments that arrive before the first.
 */
class FragmentCollector(private val nowMs: () -> Long = System::currentTimeMillis) {

    private class Assembly(
        initialTotal: Int,
        val received: MutableMap<Int, ByteArray> = mutableMapOf(),
    ) {
        var totalBytes = initialTotal
        var covered = 0
        var lastUpdateMs = 0L
    }

    private val assemblies = HashMap<Long, Assembly>()

    /**
     * Offers one fragmented IPv4 packet. Returns the reassembled IPv4 UDP
     * datagram (full packet bytes, header included) when this fragment
     * completes it, or null when more fragments are needed.
     */
    fun offer(packet: ByteArray, header: Ipv4Header): ByteArray? {
        if (!header.moreFragments && header.fragmentOffset == 0) return null
        if (header.protocol != IpPacket.PROTOCOL_UDP) return null
        val key = reassemblyKey(header.source, header.destination, header.identification)
        val now = nowMs()
        if (assemblies.size > MAX_ASSEMBLIES) {
            assemblies.entries.removeAll { now - it.value.lastUpdateMs > TIMEOUT_MS }
            if (assemblies.size > MAX_ASSEMBLIES) assemblies.clear()
        }
        val offset = header.fragmentOffset * 8
        val fragment = packet.copyOfRange(header.headerLength, packet.size)
        if (fragment.isEmpty()) return null
        val total = if (header.moreFragments) -1 else offset + fragment.size
        val assembly = assemblies.getOrPut(key) {
            Assembly(if (total > 0) total else MAX_DATAGRAM)
        }
        if (total > 0 && assembly.totalBytes != total) {
            // The datagram completed earlier than the reserved size or is a
            // conflicting retransmission; reserve the real total now.
            if (assembly.received.isEmpty() || assembly.totalBytes == MAX_DATAGRAM) {
                assembly.totalBytes = total
            } else {
                assemblies.remove(key)
                return null
            }
        }
        if (assembly.received.put(offset, fragment) != null) return null // duplicate fragment
        assembly.covered += fragment.size
        assembly.lastUpdateMs = now
        val finalTotal = if (total > 0) total else assembly.totalBytes
        if (finalTotal > 0 && finalTotal != MAX_DATAGRAM && assembly.covered == finalTotal) {
            assemblies.remove(key)
            return assemble(header, assembly)
        }
        return null
    }

    private fun assemble(header: Ipv4Header, assembly: Assembly): ByteArray {
        val out = ByteArray(header.headerLength + assembly.totalBytes)
        // Rebuild the IPv4 header with DF cleared and one total length.
        out[0] = 0x45
        IpPacket.writeU16(out, 2, out.size)
        IpPacket.writeU16(out, 4, header.identification)
        IpPacket.writeU16(out, 6, 0) // no flags, offset 0
        out[8] = header.ttl.toByte()
        out[9] = header.protocol.toByte()
        IpPacket.writeU32Int(out, 12, header.source)
        IpPacket.writeU32Int(out, 16, header.destination)
        var pos = header.headerLength
        for (offset in assembly.received.keys.sorted()) {
            val fragment = requireNotNull(assembly.received[offset])
            fragment.copyInto(out, pos)
            pos += fragment.size
        }
        return out
    }

    private fun reassemblyKey(source: Int, destination: Int, identification: Int): Long =
        (source.toLong() and 0xFFFF_FFFF shl 32) or
            ((destination.toLong() and 0xFFFF_FFFF) xor (identification.toLong() shl 16))

    /** Drops assemblies that have not completed within the timeout. */
    fun expire(nowMsValue: Long = nowMs()) {
        assemblies.entries.removeAll { nowMsValue - it.value.lastUpdateMs > TIMEOUT_MS }
    }

    companion object {
        /** Reassembly wait. Real IPv4 stacks wait 15-120s; the relay is not a router. */
        const val TIMEOUT_MS = 30_000L

        /** Bound incomplete assemblies under attack or heavy fragmentation. */
        const val MAX_ASSEMBLIES = 128

        /** Largest datagram accepted; IPv4 UDP max payload is 65507 bytes. */
        const val MAX_DATAGRAM = 65_527
    }
}
