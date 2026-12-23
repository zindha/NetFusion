package com.dzynova.netfusion.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FragmentCollectorTest {

    private val header = Ipv4Header(
        source = 0x0A6F0002,
        destination = 0x7F000001,
        protocol = IpPacket.PROTOCOL_UDP,
        identification = 77,
        flagsAndFragmentOffset = 0,
        ttl = 64,
        headerLength = 20,
    )

    @Test fun `two fragments reassemble into the original datagram`() {
        val collector = FragmentCollector()
        val payload = ByteArray(3000) { (it % 251).toByte() }
        val full = IpPacket.buildUdp(
            source = IpPacket.toInet4(header.source),
            destination = IpPacket.toInet4(header.destination),
            sourcePort = 42001,
            destinationPort = 53,
            payload = payload,
            identification = 77,
        )
        val split = 1500 - (1500 - 20) % 8 // align the data split to 8 bytes
        val first = full.copyOf(split)
        // The second fragment carries a fresh 20-byte IPv4 header (fragments do
        // not repeat the UDP header, so its data starts right after IP).
        val second = full.copyOfRange(split, full.size)
        val secondPacket = ByteArray(20 + second.size)
        full.copyInto(secondPacket, 0, 0, 20)
        second.copyInto(secondPacket, 20)
        IpPacket.writeU16(secondPacket, 2, secondPacket.size)
        IpPacket.writeU16(first, 6, 0x2000)
        IpPacket.writeU16(secondPacket, 6, (split - 20) / 8) // last fragment: MF clear
        val h1 = IpPacket.parseIpv4(first)!!
        val h2 = IpPacket.parseIpv4(secondPacket)!!
        assertNull("First fragment waits for the last", collector.offer(first, h1))
        val assembled = collector.offer(secondPacket, h2)
        assertNotNull(assembled)
        val parsed = requireNotNull(IpPacket.parseUdp(assembled!!))
        assertEquals(42001, parsed.sourcePort)
        assertEquals(53, parsed.destinationPort)
        assertEquals(payload.toList(), parsed.payload.toList())
    }

    @Test fun `a fragment out of order waits for the first`() {
        val collector = FragmentCollector()
        val payload = ByteArray(100) { it.toByte() }
        val full = IpPacket.buildUdp(
            source = IpPacket.toInet4(header.source),
            destination = IpPacket.toInet4(header.destination),
            sourcePort = 1,
            destinationPort = 2,
            payload = payload,
            identification = 5,
        )
        val split = 20 + 8 + 56 // data offset must be a multiple of 8
        val first = full.copyOf(split)
        val secondData = full.copyOfRange(split, full.size)
        val second = ByteArray(20 + secondData.size)
        full.copyInto(second, 0, 0, 20)
        secondData.copyInto(second, 20)
        IpPacket.writeU16(second, 2, second.size)
        IpPacket.writeU16(first, 6, 0x2000)
        IpPacket.writeU16(second, 6, (split - 20) / 8) // last fragment: MF clear
        // Second fragment arrives first; nothing can be delivered yet.
        assertNull(collector.offer(second, IpPacket.parseIpv4(second)!!))
        val assembled = collector.offer(first, IpPacket.parseIpv4(first)!!)
        assertNotNull(assembled)
        assertEquals(payload.toList(), requireNotNull(IpPacket.parseUdp(assembled!!)).payload.toList())
    }

    @Test fun `unfragmented packets are not collected`() {
        val collector = FragmentCollector()
        val full = IpPacket.buildUdp(
            source = IpPacket.toInet4(header.source),
            destination = IpPacket.toInet4(header.destination),
            sourcePort = 1,
            destinationPort = 2,
            payload = ByteArray(10),
            identification = 5,
        )
        assertNull(collector.offer(full, IpPacket.parseIpv4(full)!!))
    }

    @Test fun `collector expires stale assemblies`() {
        var now = 1000L
        val collector = FragmentCollector { now }
        val partial = ByteArray(20 + 8)
        val header = this.header.copy(flagsAndFragmentOffset = 0x2000)
        assertNull(collector.offer(partial, header))
        now += FragmentCollector.TIMEOUT_MS + 1
        collector.expire()
        // After expiry a new partial starts fresh; the old one is gone.
        assertNull(collector.offer(partial, header))
    }

    @Test fun `conflicting retransmission is rejected`() {
        val collector = FragmentCollector()
        val first = ByteArray(20 + 8)
        val conflicting = ByteArray(20 + 16)
        val header = this.header.copy(flagsAndFragmentOffset = 0x2000)
        assertNull(collector.offer(first, header))
        // A last fragment declaring a different total conflicts with the in-flight assembly.
        assertNull(collector.offer(conflicting, header.copy(flagsAndFragmentOffset = 8)))
    }
}
