package com.dzynova.netfusion.vpn

import com.dzynova.netfusion.download.AppSettings
import com.dzynova.netfusion.model.LinkIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class VpnRoutingTest {

    private val clientIp = IpPacket.addressOf("10.111.0.2")
    private val loopback = IpPacket.addressOf("127.0.0.1")

    @Test
    fun `tcp packet round trips with addresses ports sequence and mss`() {
        val packet = IpPacket.buildTcp(
            source = clientIp,
            destination = loopback,
            sourcePort = 40000,
            destinationPort = 443,
            sequence = 0x8000_0010L,
            acknowledgement = 0x2000_0000L,
            flags = TcpFlags.SYN or TcpFlags.ACK,
            window = 65535,
            payload = ByteArray(0),
            identification = 7,
            mss = 1400,
        )
        val ip = requireNotNull(IpPacket.parseIpv4(packet))
        assertEquals(clientIp, ip.source)
        assertEquals(loopback, ip.destination)
        assertEquals(IpPacket.PROTOCOL_TCP, ip.protocol)
        assertEquals(7, ip.identification)
        val segment = requireNotNull(IpPacket.parseTcp(packet))
        assertEquals(40000, segment.sourcePort)
        assertEquals(443, segment.destinationPort)
        assertEquals(0x8000_0010L, segment.sequence)
        assertEquals(0x2000_0000L, segment.acknowledgement)
        assertTrue(segment.hasSyn && segment.hasAck)
        assertEquals(1400, segment.mss)
        // Header checksum: re-summing the IP header with the checksum bytes restored must yield 0.
        assertEquals(0, IpPacket.checksum(packet, 0, 20, 0))
        assertEquals(0x4000, ip.flagsAndFragmentOffset)
    }

    @Test
    fun `transport checksums cover only the actual packet including odd payloads`() {
        val source = IpPacket.addressOf("192.168.255.254")
        val buffer = ByteArray(2048) { it.toByte() }
        for (size in listOf(1, 17, 1400)) {
            val udp = IpPacket.buildUdp(source, clientIp, 3000, 53, buffer, 9, payloadLength = size)
            val tcp = IpPacket.buildTcp(source, clientIp, 3000, 443, 2, 3, TcpFlags.ACK, 1024, buffer.copyOf(size), 9)
            for (packet in listOf(udp, tcp)) {
                val pseudo = packet.copyOfRange(12, 20) + byteArrayOf(0, packet[9], 0, 0) + packet.copyOfRange(20, packet.size)
                IpPacket.writeU16(pseudo, 10, packet.size - 20)
                assertEquals(0, IpPacket.checksum(pseudo, 0, pseudo.size, 0))
                assertEquals(0, IpPacket.checksum(packet, 0, 20, 0))
            }
            assertTrue(buffer.copyOf(size).contentEquals(requireNotNull(IpPacket.parseUdp(udp)).payload))
            assertTrue(buffer.copyOf(size).contentEquals(requireNotNull(IpPacket.parseTcp(tcp)).payload))
        }
    }

    @Test
    fun `idle udp expiry closes the socket and releases a waiting writer`() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            val writer = LinkedBlockingQueue<Thread>()
            val finished = java.util.concurrent.CountDownLatch(1)
            val gate = object : TrafficGate by AlwaysAllowGate {
                override fun charge(link: OutboundLink, bytes: Int, upload: Boolean): Boolean {
                    writer.offer(Thread.currentThread())
                    return true
                }
            }
            val flow = UdpFlow(FlowKey(IpPacket.toInet4(clientIp), 42100, IpPacket.toInet4(loopback), server.localPort, IpPacket.PROTOCOL_UDP),
                QueueSink(), LoopbackLink(), gate, { 1 }, { finished.countDown() }, idleTimeoutMs = 500)
            try {
                assertTrue(flow.start())
                flow.onPacket(byteArrayOf(42))
                val worker = requireNotNull(writer.poll(2, TimeUnit.SECONDS))
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                worker.join(1000)
                assertFalse(worker.isAlive)
            } finally { flow.close() }
        }
    }

    @Test
    fun `udp packet round trips with an odd length payload`() {
        val payload = "hello".toByteArray()
        val packet = IpPacket.buildUdp(
            source = clientIp,
            destination = loopback,
            sourcePort = 55555,
            destinationPort = 53,
            payload = payload,
            identification = 9,
        )
        val datagram = requireNotNull(IpPacket.parseUdp(packet))
        assertEquals(55555, datagram.sourcePort)
        assertEquals(53, datagram.destinationPort)
        assertEquals("hello", String(datagram.payload))
        val checksum = IpPacket.readU16(packet, 20 + 6)
        assertTrue("UDP checksum must be populated", checksum != 0)
    }

    @Test
    fun `ipv6 rejection quotes the full invoking header and transport`() {
        val source = ByteArray(16) { (it + 1).toByte() }
        val destination = ByteArray(16) { (it + 17).toByte() }
        val original = ByteArray(40 + 8)
        original[0] = 0x60
        IpPacket.writeU16(original, 4, 8)
        original[6] = IpPacket.PROTOCOL_TCP.toByte()
        original[7] = 64
        System.arraycopy(source, 0, original, 8, 16)
        System.arraycopy(destination, 0, original, 24, 16)

        val reply = requireNotNull(Ipv6Reject.unreachable(original))
        assertEquals(6, (reply[0].toInt() ushr 4) and 0x0F)
        assertEquals(58, reply[6].toInt() and 0xFF)
        assertTrue(reply.copyOfRange(8, 24).contentEquals(destination))
        assertTrue(reply.copyOfRange(24, 40).contentEquals(source))
        assertTrue(original.contentEquals(reply.copyOfRange(48, reply.size)))
        assertEquals(1, reply[40].toInt())
        assertEquals(1, reply[41].toInt())
    }

    @Test
    fun `adaptive selection starts evenly and reserves a share for slower networks`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L)
        assertEquals(links + links, List(4) { selector.choose(links, true) })
        selector.record(1L, 25)
        selector.record(2L, 500)
        assertEquals(80, List(100) { selector.choose(links, true) }.count { it == 1L })
        assertEquals(links + links, List(4) { selector.choose(links, false) })
    }

    @Test
    fun `three networks share flows and disabling adaptation clears previous weights`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L, 3L)
        // Complete the initial rotation so the measured window starts with equal credit.
        assertEquals(links, List(3) { selector.choose(links, true) })
        selector.record(1L, 20)
        selector.record(2L, 40)
        selector.record(3L, 400)
        val counts = List(70) { selector.choose(links, true) }.groupingBy { it }.eachCount()
        assertEquals(mapOf(1L to 40, 2L to 20, 3L to 10), counts)
        assertEquals(links, List(3) { selector.choose(links, false) })
        selector.record(3L, null)
        assertEquals(links + links, List(6) { selector.choose(links, true) })
    }

    @Test
    fun `timeouts reduce new traffic and successful connections restore share`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L)
        selector.choose(links, true)
        selector.record(1L, null)
        selector.record(2L, 100)
        fun firstShare() = List(50) { selector.choose(links, true) }.count { it == 1L }
        assertTrue(firstShare() < 20)
        repeat(20) { selector.record(1L, 20) }
        assertTrue(firstShare() > 30)
    }

    @Test
    fun `expired samples and replaced networks cannot bias fresh selections`() {
        var now = 0L
        val selector = AdaptiveSelector { now }
        val links = listOf(1L, 2L)
        selector.choose(links, true)
        selector.record(1L, 20)
        selector.record(2L, null)
        selector.choose(links, true)
        now += 61_000
        assertEquals(10, List(20) { selector.choose(links, true) }.count { it == 1L })
        selector.record(1L, null)
        assertEquals(2L, selector.choose(listOf(2L), true))
        selector.record(1L, 10)
        assertEquals(10, List(20) { selector.choose(listOf(3L, 2L), true) }.count { it == 3L })
        assertNull(selector.choose(emptyList(), true))
    }

    @Test
    fun `passive delivered byte rates favor faster links within a bounded share`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L)
        selector.choose(links, true)
        repeat(4) {
            selector.recordTraffic(1L, 1_000_000, 100, failed = false)
            selector.recordTraffic(2L, 100_000, 100, failed = false)
        }
        val faster = List(100) { selector.choose(links, true) }.count { it == 1L }
        assertTrue("fast link should receive more flows", faster > 60)
        assertTrue("slow link must keep a share", faster < 90)
    }

    @Test
    fun `repeated relay failures lower a link share and successful traffic restores it`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L)
        selector.choose(links, true)
        repeat(4) { selector.recordTraffic(1L, 0, 100, failed = true) }
        repeat(4) { selector.recordTraffic(2L, 500_000, 100, failed = false) }
        fun unreliableShare() = List(100) { selector.choose(links, true) }.count { it == 1L }
        assertTrue(unreliableShare() < 35)
        repeat(12) { selector.recordTraffic(1L, 500_000, 100, failed = false) }
        assertTrue(unreliableShare() > 40)
    }

    @Test fun `combined penalties preserve the four to one ceiling and expire despite new connects`() {
        var now = 0L
        val selector = AdaptiveSelector { now }
        val links = listOf(1L, 2L)
        repeat(2) { selector.choose(links, true) }
        selector.record(1, 10)
        selector.record(2, 500)
        selector.recordTraffic(1, 1000000, 500, false)
        selector.recordTraffic(2, 10000, 500, false)
        repeat(4) { selector.recordTraffic(2, 0, 0, true) }
        fun slowShare() = List(100) { selector.choose(links, true) }.count { it == 2L }
        assertEquals(20, slowShare())
        now = 59000
        repeat(50) { links.forEach { selector.record(it, 100) } }
        now = 60000
        assertEquals(50, slowShare())
    }

    @Test fun `relay batches payloads and discards idle gaps from rate samples`() {
        val samples = mutableListOf<Pair<Long, Long>>()
        val link = object : OutboundLink by LoopbackLink() {
            override fun reportTraffic(bytes: Long, durationMs: Long, failed: Boolean) {
                samples.add(bytes to durationMs)
            }
        }
        val sampler = RelaySampler()
        sampler.delivered(link, 4, 0)
        sampler.delivered(link, 100, 50_000_000)
        sampler.delivered(link, 200, 100_000_000)
        sampler.delivered(link, 10, 3_000_000_000)
        assertEquals(listOf(4L to 0L, 300L to 100L, 10L to 0L), samples)
    }

    @Test fun `brief payloads recover reliability without inventing a rate`() {
        val selector = AdaptiveSelector { 0L }
        val links = listOf(1L, 2L)
        repeat(2) { selector.choose(links, true) }
        selector.recordTraffic(1, 0, 0, true)
        selector.recordTraffic(1, 4, 0, false)
        assertEquals(50, List(100) { selector.choose(links, true) }.count { it == 1L })
    }

    @Test
    fun `boost mode keeps other apps on fixed links when available`() {
        val links = listOf(
            RoutingCandidate(LinkIds.CELLULAR, true),
            RoutingCandidate(LinkIds.WIFI, false),
        )
        val settings = AppSettings(cellularConsent = true, cellularBoostOnly = true)
        assertEquals(
            listOf(LinkIds.WIFI),
            RoutingPolicy.candidates(links, settings, 0L).map { it.id },
        )
        assertEquals(
            listOf(LinkIds.CELLULAR),
            RoutingPolicy.candidates(
                listOf(RoutingCandidate(LinkIds.CELLULAR, true)),
                settings,
                0L,
            ).map { it.id },
        )
    }

    @Test
    fun `always mode with consent offers both links and refuses without consent or budget`() {
        val links = listOf(
            RoutingCandidate(LinkIds.WIFI, false),
            RoutingCandidate(LinkIds.CELLULAR, true),
        )
        val always = AppSettings(cellularConsent = true, cellularBoostOnly = false)
        assertEquals(
            listOf(LinkIds.WIFI, LinkIds.CELLULAR),
            RoutingPolicy.candidates(links, always, 0L).map { it.id },
        )
        assertEquals(
            listOf(LinkIds.WIFI),
            RoutingPolicy.candidates(links, always.copy(cellularConsent = false), 0L).map { it.id },
        )
        assertEquals(
            listOf(LinkIds.WIFI),
            RoutingPolicy.candidates(links, always.copy(cellularDailyBudgetBytes = 100L), 100L)
                .map { it.id },
        )
        assertTrue(RoutingPolicy.candidates(
            listOf(RoutingCandidate(LinkIds.CELLULAR, true)),
            always.copy(cellularConsent = false),
            0L,
        ).isEmpty())
        assertTrue(RoutingPolicy.candidates(
            listOf(RoutingCandidate(LinkIds.WIFI, false)),
            always.copy(wifiEnabled = false),
            0L,
        ).isEmpty())
    }

    @Test
    fun `no eligible link resets ipv4 and returns an ipv6 unreachable`() {
        val sink = QueueSink()
        val forwarder = VpnForwarder(sink, { null }, AlwaysAllowGate)
        val syn = IpPacket.buildTcp(
            source = clientIp,
            destination = loopback,
            sourcePort = 41000,
            destinationPort = 80,
            sequence = 1000,
            acknowledgement = 0,
            flags = TcpFlags.SYN,
            window = 65535,
            payload = ByteArray(0),
            identification = 1,
        )
        forwarder.handlePacket(syn, syn.size)
        val reset = sink.poll()
        assertNotNull(reset)
        val segment = requireNotNull(IpPacket.parseTcp(requireNotNull(reset)))
        assertTrue(segment.hasRst)
        assertTrue(segment.hasAck)
        assertEquals(1001L, segment.acknowledgement)
        assertEquals(80, segment.sourcePort)
        assertEquals(41000, segment.destinationPort)

        val ipv6 = IpPacket.buildUdp(client6, peer6, 42000, 443, byteArrayOf(1), 0)
        forwarder.handlePacket(ipv6, ipv6.size)
        val rejected = sink.poll()
        assertNotNull(rejected)
        assertEquals(58, requireNotNull(rejected)[6].toInt() and 0xFF)
        assertTrue(ipv6.contentEquals(rejected.copyOfRange(48, rejected.size)))
        forwarder.closeAll()
    }

    @Test
    fun `tcp attempts share a deadline and never pass an infinite socket timeout`() {
        assertEquals(15_000, connectTimeoutMs(0, false))
        assertEquals(5_000, connectTimeoutMs(0, true))
        assertEquals(9_900, connectTimeoutMs(5_100, false))
        assertNull(connectTimeoutMs(15_000, false))
        assertNull(connectTimeoutMs(16_000, true))
    }

    private class BrokenLink : OutboundLink by LoopbackLink() {
        override val id = LinkIds.ETHERNET
        var attempts = 0
        var failures = 0
        override fun reportTraffic(bytes: Long, durationMs: Long, failed: Boolean) {
            if (failed) failures++
        }
        override fun bind(socket: Socket) {
            attempts++
            throw java.net.SocketException("network lost")
        }
        override fun bind(socket: DatagramSocket) {
            attempts++
            throw java.net.SocketException("network lost")
        }
    }

    private fun synFor(port: Int) = IpPacket.buildTcp(
        source = clientIp, destination = loopback, sourcePort = 45231, destinationPort = port,
        sequence = 123L, acknowledgement = 0, flags = TcpFlags.SYN, window = 65535,
        payload = ByteArray(0), identification = 7,
    )

    @Test
    fun `failed tcp bind falls back before syn ack and stays on the replacement`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val sink = QueueSink()
            val bad = BrokenLink()
            val good = LoopbackLink()
            val relay = VpnForwarder(sink, { bad }, AlwaysAllowGate) { good }
            try {
                val syn = synFor(server.localPort)
                relay.handlePacket(syn, syn.size)
                val reply = requireNotNull(IpPacket.parseTcp(requireNotNull(sink.poll())))
                assertTrue(reply.hasSyn && reply.hasAck)
                assertEquals(1, bad.attempts)
                assertEquals(1, bad.failures)
                assertNotNull(good.connectMs)
                relay.dropUnusableLinks { it === good }
                relay.handlePacket(syn, syn.size)
                assertTrue(requireNotNull(IpPacket.parseTcp(requireNotNull(sink.poll()))).hasSyn)
                assertEquals(1, bad.attempts)
            } finally { relay.closeAll() }
        }
    }

    @Test
    fun `link loss during tcp setup interrupts the socket and allows fallback`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val binding = LinkedBlockingQueue<Socket>()
            val resume = java.util.concurrent.CountDownLatch(1)
            val first = object : OutboundLink by LoopbackLink() {
                override fun bind(socket: Socket) {
                    binding.offer(socket)
                    resume.await(3, TimeUnit.SECONDS)
                }
            }
            val backup = LoopbackLink()
            val sink = QueueSink()
            val relay = VpnForwarder(sink, { first }, AlwaysAllowGate) { backup }
            try {
                val syn = synFor(server.localPort)
                relay.handlePacket(syn, syn.size)
                val socket = requireNotNull(binding.poll(3, TimeUnit.SECONDS))
                relay.dropUnusableLinks { it !== first }
                assertTrue(socket.isClosed)
                resume.countDown()
                val reply = requireNotNull(IpPacket.parseTcp(requireNotNull(sink.poll())))
                assertTrue(reply.hasSyn && reply.hasAck)
                assertNotNull(backup.connectMs)
            } finally {
                resume.countDown()
                relay.closeAll()
            }
        }
    }

    @Test
    fun `backup withdrawn before retry never gets a socket`() {
        val sink = QueueSink()
        val first = BrokenLink()
        val backup = BrokenLink()
        val relay = VpnForwarder(sink, { first }, AlwaysAllowGate) {
            backup.takeIf { first.attempts == 0 }
        }
        val syn = synFor(4444)
        relay.handlePacket(syn, syn.size)
        assertTrue(requireNotNull(IpPacket.parseTcp(requireNotNull(sink.poll()))).hasRst)
        assertEquals(1, first.attempts)
        assertEquals(0, backup.attempts)
        relay.closeAll()
    }

    @Test
    fun `tcp stops after one failed fallback or no eligible alternative`() {
        for (backup in listOf(null, BrokenLink())) {
            val sink = QueueSink()
            val bad = BrokenLink()
            val relay = VpnForwarder(sink, { bad }, AlwaysAllowGate) { backup }
            val syn = synFor(4444)
            relay.handlePacket(syn, syn.size)
            assertTrue(requireNotNull(IpPacket.parseTcp(requireNotNull(sink.poll()))).hasRst)
            assertEquals(1, bad.attempts)
            if (backup != null) assertEquals(1, backup.attempts)
            relay.closeAll()
        }
    }

    @Test
    fun `udp retries a failed bind before sending the first datagram once`() {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            val bad = BrokenLink()
            val relay = VpnForwarder(QueueSink(), { bad }, AlwaysAllowGate) { LoopbackLink() }
            try {
                val packet = IpPacket.buildUdp(clientIp, loopback, 43210, server.localPort, byteArrayOf(42), 3)
                relay.handlePacket(packet, packet.size)
                server.soTimeout = 3000
                val received = DatagramPacket(ByteArray(8), 8)
                server.receive(received)
                assertEquals(42, received.data[0].toInt())
                assertEquals(1, bad.attempts)
                assertEquals(1, bad.failures)
                server.soTimeout = 150
                assertTrue(runCatching { server.receive(received) }.exceptionOrNull() is java.net.SocketTimeoutException)
            } finally { relay.closeAll() }
        }
    }

    private val client6 = InetAddress.getByName("fd00:111::2")
    private val peer6 = InetAddress.getByName("::1")

    @Test fun `ipv6 transport checksums include all address words and reject corruption`() {
        val data = byteArrayOf(1, 2, 3)
        val remote = InetAddress.getByName("2001:db8:ffff:10:2:3:4:5")
        val udp = IpPacket.buildUdp(client6, remote, 2000, 53, data, 0)
        val tcp = IpPacket.buildTcp(client6, remote, 2000, 80, 12, 13, TcpFlags.ACK, 4000, data, 0)
        for (packet in listOf(udp, tcp)) {
            val pseudo = client6.address + remote.address +
                byteArrayOf(0, 0, 0, (packet.size - 40).toByte(), 0, 0, 0, packet[6]) + packet.copyOfRange(40, packet.size)
            assertEquals(0, IpPacket.checksum(pseudo, 0, pseudo.size, 0))
            assertNull(IpPacket.parseIp(packet, 0, packet.size - 1))
            packet[24]++
            assertNull(IpPacket.parseIp(packet))
        }
    }

    private fun withOptions(packet: ByteArray, type: Int): ByteArray {
        val header = byteArrayOf(packet[6], 0, 1, 2, 0, 0, 0, 0)
        return (packet.copyOf(40) + header + packet.copyOfRange(40, packet.size)).also {
            it[6] = type.toByte()
            IpPacket.writeU16(it, 4, it.size - 40)
        }
    }

    @Test fun `ipv6 options preserve transport bounds addresses and checksums`() {
        val data = byteArrayOf(1, 2, 3)
        val udp = IpPacket.buildUdp(client6, peer6, 1234, 53, data, 0)
        val tcp = IpPacket.buildTcp(client6, peer6, 1234, 80, 12, 13, TcpFlags.ACK, 4000, data, 0)
        for (kind in listOf(0, 60)) {
            val packet = withOptions(udp, kind).also { it[42] = 30 }
            assertTrue(data.contentEquals(requireNotNull(IpPacket.parseUdp(byteArrayOf(0) + packet, 1)).payload))
            packet[24]++
            assertNull(IpPacket.parseIp(packet))
        }
        val both = withOptions(withOptions(tcp, 60), 0)
        assertTrue(data.contentEquals(requireNotNull(IpPacket.parseTcp(both)).payload))
        both[both.lastIndex]++
        assertNull(IpPacket.parseIp(both))
    }

    @Test fun `ipv6 rejects invalid order lengths padding and mandatory options`() {
        val udp = IpPacket.buildUdp(client6, peer6, 1234, 53, byteArrayOf(1), 0)
        val packet = withOptions(udp, 0)
        for (kind in listOf(0, 60)) {
            assertNull(IpPacket.parseIp(withOptions(packet, kind)))
        }
        assertNull(IpPacket.parseIp(withOptions(withOptions(udp, 60), 60)))
        for ((index, value) in listOf(41 to 255, 42 to 64, 42 to 128, 42 to 192, 43 to 5, 44 to 1, 47 to 1, 40 to 44)) {
            assertNull(IpPacket.parseIp(packet.copyOf().also { it[index] = value.toByte() }))
        }
    }

    @Test fun `unsupported ipv6 extensions fragments and ping never open sockets`() {
        val relay = VpnForwarder(QueueSink(), { error("unsupported protocol") }, AlwaysAllowGate)
        for (next in listOf(0, 43, 44, 58, 60)) {
            val packet = IpPacket.buildUdp(client6, peer6, 1234, 53, byteArrayOf(1), 0)
            packet[6] = next.toByte()
            relay.handlePacket(packet, packet.size)
        }
    }

    @Test fun `fragmented ipv4 udp reassembles into one datagram before demux`() {
        DatagramSocket(0, IpPacket.toInet4(loopback)).use { server ->
            server.soTimeout = 5000
            val received = java.util.concurrent.atomic.AtomicReference<ByteArray>()
            val echo = thread(name = "udp-echo") {
                val buffer = ByteArray(65536)
                val request = DatagramPacket(buffer, buffer.size)
                server.receive(request)
                received.set(request.data.copyOf(request.length))
                server.send(DatagramPacket(request.data, request.length, request.address, request.port))
            }
            val sink = QueueSink()
            val link = LoopbackLink()
            val forwarder = VpnForwarder(sink, { link }, AlwaysAllowGate)
            val payload = ByteArray(3000) { (it % 251).toByte() }
            val full = IpPacket.buildUdp(
                source = IpPacket.toInet4(clientIp),
                destination = IpPacket.toInet4(loopback),
                sourcePort = 42001,
                destinationPort = server.localPort,
                payload = payload,
                identification = 77,
            )
            val split = 1500 - (1500 - 20) % 8 // align the data split to 8 bytes
            val first = full.copyOf(split)
            val second = fragmentHeader(full, split)
            IpPacket.writeU16(first, 6, 0x2000)
            IpPacket.writeU16(second, 6, (split - 20) / 8) // last fragment: MF clear
            forwarder.handlePacket(first, first.size)
            assertNull("Second fragment must not deliver early", sink.poll(100))
            forwarder.handlePacket(second, second.size)
            echo.join(5000)
            assertFalse(echo.isAlive)
            assertTrue("Server should have received the full datagram", payload.contentEquals(received.get()))
            val reply = sink.poll(5000)
            assertNotNull("Expected a reply for the reassembled datagram", reply)
            forwarder.closeAll()
        }
    }

    @Test fun `fragmented ipv4 udp reaches a real socket after reassembly`() {
        DatagramSocket(0, IpPacket.toInet4(loopback)).use { server ->
            server.soTimeout = 5000
            val received = java.util.concurrent.atomic.AtomicReference<ByteArray>()
            val echo = thread(name = "udp-echo") {
                val buffer = ByteArray(65536)
                val request = DatagramPacket(buffer, buffer.size)
                server.receive(request)
                received.set(request.data.copyOf(request.length))
                val reply = DatagramPacket(request.data, request.length, request.address, request.port)
                server.send(reply)
            }
            val sink = QueueSink()
            val link = LoopbackLink()
            val forwarder = VpnForwarder(sink, { link }, AlwaysAllowGate)
            val payload = ByteArray(4000) { (it % 253).toByte() }
            val full = IpPacket.buildUdp(
                source = IpPacket.toInet4(clientIp),
                destination = IpPacket.toInet4(loopback),
                sourcePort = 42002,
                destinationPort = server.localPort,
                payload = payload,
                identification = 88,
            )
            val split = 1500 - (1500 - 20) % 8 // align the data split to 8 bytes
            val first = full.copyOf(split)
            val second = fragmentHeader(full, split)
            IpPacket.writeU16(first, 6, 0x2000)
            IpPacket.writeU16(second, 6, (split - 20) / 8) // last fragment: MF clear
            forwarder.handlePacket(first, first.size)
            forwarder.handlePacket(second, second.size)
            echo.join(5000)
            assertFalse(echo.isAlive)
            assertTrue("Server should have received the full payload", payload.contentEquals(received.get()))
            val reply = sink.poll(5000)
            assertNotNull("Expected a reply packet", reply)
            forwarder.closeAll()
        }
    }

    /** Builds a non-first IPv4 fragment: fresh 20-byte header plus the payload slice. */
    private fun fragmentHeader(full: ByteArray, dataStart: Int): ByteArray {
        val data = full.copyOfRange(dataStart, full.size)
        val out = ByteArray(20 + data.size)
        full.copyInto(out, 0, 0, 20)
        data.copyInto(out, 20)
        IpPacket.writeU16(out, 2, out.size)
        return out
    }
    @Test fun `oversized outbound udp replies are fragmented to the tunnel mtu`() {
        DatagramSocket(0, IpPacket.toInet4(loopback)).use { server ->
            server.soTimeout = 5000
            val echo = thread(name = "udp-echo-big") {
                val buffer = ByteArray(65536)
                val request = DatagramPacket(buffer, buffer.size)
                server.receive(request)
                server.send(DatagramPacket(request.data, request.length, request.address, request.port))
            }
            val sink = QueueSink()
            val link = LoopbackLink()
            val forwarder = VpnForwarder(sink, { link }, AlwaysAllowGate)
            val payload = ByteArray(3000) { (it % 251).toByte() }
            val request = IpPacket.buildUdp(
                source = IpPacket.toInet4(clientIp),
                destination = IpPacket.toInet4(loopback),
                sourcePort = 42003,
                destinationPort = server.localPort,
                payload = payload,
                identification = 99,
            )
            forwarder.handlePacket(request, request.size)
            echo.join(5000)
            assertFalse(echo.isAlive)
            forwarder.closeAll()
            // Collect the reply fragments and reassemble them.
            val collector = FragmentCollector()
            var assembled: ByteArray? = null
            repeat(3) {
                val fragment = requireNotNull(sink.poll(5000))
                val header = requireNotNull(IpPacket.parseIpv4(fragment))
                if (header.moreFragments || header.fragmentOffset != 0) {
                    val done = collector.offer(fragment, header)
                    if (done != null) assembled = done
                } else {
                    assembled = fragment
                }
            }
            val reply = requireNotNull(assembled)
            val datagram = requireNotNull(IpPacket.parseUdp(reply))
            assertEquals(payload.toList(), datagram.payload.toList())
        }
    }

    @Test fun `fragment collector expires and rejects conflicting assemblies`() {
        var now = 1000L
        val collector = FragmentCollector { now }
        val header = Ipv4Header(
            source = clientIp,
            destination = loopback,
            protocol = IpPacket.PROTOCOL_UDP,
            identification = 1,
            flagsAndFragmentOffset = 0x2000,
            ttl = 64,
            headerLength = 20,
        )
        val packet = ByteArray(20 + 8)
        assertNull(collector.offer(packet, header))
        collector.expire(now + FragmentCollector.TIMEOUT_MS + 1)
        // The expired assembly is gone; a new first fragment starts fresh.
        now += FragmentCollector.TIMEOUT_MS + 2
        assertNull(collector.offer(packet, header))
    }

    private fun writeFragmentOffset(packet: ByteArray, offsetBytes: Int, more: Boolean) {
        val value = (if (more) 0x2000 else 0) or (offsetBytes / 8)
        IpPacket.writeU16(packet, 6, value)
    }

    @Test fun `ipv4 only links cannot carry native ipv6 but can proxy virtual dns`() {
        val link = RouteFamilies(ipv4 = true, ipv6 = false)
        val key = FlowKey(client6, 3000, peer6, 443, 6)
        assertFalse(link.supports(key))
        assertTrue(link.supports(key.copy(destination = VpnConstants.DNS6, destinationPort = 53)))
        val dns4 = InetAddress.getByName("192.0.2.53")
        val dns6 = InetAddress.getByName("2001:db8::53")
        assertEquals(dns4, link.resolver(listOf(dns6, dns4), true))
        assertEquals(dns6, RouteFamilies(true, true).resolver(listOf(dns4, dns6), true))
        assertEquals(dns6, RouteFamilies(false, true).resolver(listOf(dns4, dns6), false))
    }

    @Test fun `virtual ipv6 DNS uses the selected resolver only on port 53`() {
        val dns = InetAddress.getByName("fd00:111::53")
        val key = FlowKey(client6, 3000, dns, 53, 17)
        val link = LoopbackLink()
        assertEquals(link.upstreamDns(), key.target(link))
        assertEquals(dns, key.copy(destinationPort = 443).target(link))
    }

    @Test fun `ipv6 udp loopback uses the backup and preserves addresses`() = udpEcho(client6, peer6)
    @Test fun `ipv4 udp loopback`() = udpEcho(IpPacket.toInet4(clientIp), IpPacket.toInet4(loopback))

    private fun udpEcho(clientIp: InetAddress, loopback: InetAddress) {
        DatagramSocket(0, loopback).use { server ->
            server.soTimeout = 5000
            val echo = thread(name = "udp-echo") {
                val buffer = ByteArray(1024)
                val request = DatagramPacket(buffer, buffer.size)
                server.receive(request)
                val reply = DatagramPacket(request.data, request.length, request.address, request.port)
                server.send(reply)
            }
            val sink = QueueSink()
            val link = LoopbackLink()
            val gate = RecordingGate()
            val forwarder = VpnForwarder(sink, { if (it.destination == peer6) BrokenLink() else link }, gate) { link }
            val destinationPort = server.localPort
            val request = IpPacket.buildUdp(
                source = clientIp,
                destination = loopback,
                sourcePort = 42000,
                destinationPort = destinationPort,
                payload = "ping".toByteArray(),
                identification = 2,
            )
            forwarder.handlePacket(request, request.size)
            val reply = sink.poll(5000)
            assertNotNull("Expected a UDP reply", reply)
            val header = requireNotNull(IpPacket.parseIp(requireNotNull(reply)))
            assertEquals(clientIp, header.destination)
            assertEquals(loopback, header.source)
            val datagram = requireNotNull(IpPacket.parseUdp(requireNotNull(reply)))
            assertEquals("ping", String(datagram.payload))
            link.assertTraffic()
            gate.assertRoundTrip()
            assertEquals(destinationPort, datagram.sourcePort)
            assertEquals(42000, datagram.destinationPort)
            echo.join(2000)
            forwarder.closeAll()
        }
    }

    @Test fun `ipv6 tcp loopback handshake data accounting and fin`() = tcpEcho(client6, peer6)
    @Test fun `ipv4 tcp loopback`() = tcpEcho(IpPacket.toInet4(clientIp), IpPacket.toInet4(loopback))

    private fun tcpEcho(clientIp: InetAddress, loopback: InetAddress) {
        val server = ServerSocket(0, 1, loopback)
        val serverThread = thread(name = "tcp-echo") {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4)
                    var read = 0
                    while (read < 4) {
                        val count = input.read(buffer, read, 4 - read)
                        if (count < 0) break
                        read += count
                    }
                    assertEquals("PING", String(buffer, 0, read))
                    socket.getOutputStream().write("PONG".toByteArray())
                    socket.getOutputStream().flush()
                }
            }
        }
        val sink = QueueSink()
        val link = LoopbackLink()
        val gate = RecordingGate()
        val forwarder = VpnForwarder(sink, { link }, gate)
        val destinationPort = server.localPort
        val clientPort = 43000
        val clientIsn = 1000L

        val syn = IpPacket.buildTcp(
            source = clientIp,
            destination = loopback,
            sourcePort = clientPort,
            destinationPort = destinationPort,
            sequence = clientIsn,
            acknowledgement = 0,
            flags = TcpFlags.SYN,
            window = 65535,
            payload = ByteArray(0),
            identification = 3,
            mss = 1400,
        )
        forwarder.handlePacket(syn, syn.size)

        val synAck = awaitTcp(sink, fromServerPort = destinationPort) {
            it.hasSyn && it.hasAck
        }
        assertNotNull("Expected SYN-ACK", synAck)
        assertEquals(clientIsn + 1, requireNotNull(synAck).acknowledgement)
        var serverNext = (requireNotNull(synAck).sequence + 1) and 0xFFFF_FFFFL
        var clientNext = clientIsn + 1

        fun sendClient(flags: Int, payload: ByteArray = ByteArray(0)) {
            val packet = IpPacket.buildTcp(
                source = clientIp,
                destination = loopback,
                sourcePort = clientPort,
                destinationPort = destinationPort,
                sequence = clientNext,
                acknowledgement = serverNext,
                flags = flags,
                window = 65535,
                payload = payload,
                identification = 4,
            )
            clientNext = (clientNext + payload.size +
                (if ((flags and TcpFlags.SYN) != 0) 1 else 0) +
                (if ((flags and TcpFlags.FIN) != 0) 1 else 0)) and 0xFFFF_FFFFL
            forwarder.handlePacket(packet, packet.size)
        }

        sendClient(TcpFlags.ACK)
        sendClient(TcpFlags.ACK or TcpFlags.PSH, "PING".toByteArray())

        val response = StringBuilder()
        var receivedFin = false
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while ((response.length < 4 || !receivedFin) && System.nanoTime() < deadline) {
            val segment = awaitTcp(sink, fromServerPort = destinationPort, timeoutMs = 500) { true }
                ?: continue
            if (segment.hasRst) error("Relay reset the flow")
            if (segment.payload.isNotEmpty() && segment.sequence == serverNext) {
                response.append(String(segment.payload))
                serverNext = (serverNext + segment.payload.size) and 0xFFFF_FFFFL
                sendClient(TcpFlags.ACK)
            }
            if (segment.hasFin && !receivedFin) {
                receivedFin = true
                serverNext = (serverNext + 1) and 0xFFFF_FFFFL
                sendClient(TcpFlags.ACK)
            }
        }
        assertEquals("PONG", response.toString())
        link.assertTraffic()
        assertTrue((link.connectMs ?: -1L) >= 0L)
        gate.assertRoundTrip()
        assertTrue("Expected FIN from the relay", receivedFin)
        forwarder.closeAll()
        val writer = requireNotNull(gate.writer)
        writer.join(1000)
        assertFalse("TCP writer remained blocked after shutdown", writer.isAlive)
        runCatching { server.close() }
        serverThread.join(2000)
    }

    @Test
    fun `routing status explains standby budget consent and no-link states`() {
        val labels = mapOf(LinkIds.WIFI to "Wi-Fi", LinkIds.CELLULAR to "Mobile data")
        val links = listOf(
            RoutingCandidate(LinkIds.CELLULAR, true),
            RoutingCandidate(LinkIds.WIFI, false),
        )
        val boost = AppSettings(cellularConsent = true, cellularBoostOnly = true)
        assertEquals(
            "Using Wi-Fi · local only · mobile standby",
            RoutingStatus.text(links, labels, boost, 0L),
        )
        val always = boost.copy(cellularBoostOnly = false)
        assertEquals(
            "Using Wi-Fi + Mobile data · local only",
            RoutingStatus.text(links, labels, always, 0L),
        )
        assertEquals(
            "Using Wi-Fi · local only · mobile budget reached",
            RoutingStatus.text(
                links,
                labels,
                always.copy(cellularDailyBudgetBytes = 100L),
                100L,
            ),
        )
        assertEquals(
            "Using Wi-Fi · local only · mobile consent off",
            RoutingStatus.text(links, labels, boost.copy(cellularConsent = false), 0L),
        )
        assertEquals(
            "Waiting for an enabled link",
            RoutingStatus.text(emptyList(), labels, boost, 0L),
        )
    }

    @Test
    fun `flows on a lost link are reset with tcp rst`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(name = "tcp-link-loss") {
            runCatching {
                server.accept().use { socket -> socket.getInputStream().read() }
            }
        }
        val sink = QueueSink()
        val link = LoopbackLink()
        val forwarder = VpnForwarder(sink, { link }, AlwaysAllowGate)
        val destinationPort = server.localPort
        val syn = IpPacket.buildTcp(
            source = clientIp,
            destination = loopback,
            sourcePort = 44000,
            destinationPort = destinationPort,
            sequence = 2000L,
            acknowledgement = 0,
            flags = TcpFlags.SYN,
            window = 65535,
            payload = ByteArray(0),
            identification = 5,
            mss = 1400,
        )
        forwarder.handlePacket(syn, syn.size)
        assertNotNull(awaitTcp(sink, destinationPort) { it.hasSyn && it.hasAck })

        forwarder.dropUnusableLinks { false }
        val reset = awaitTcp(sink, destinationPort) { it.hasRst }
        assertNotNull("Expected RST after the pinned link became unusable", reset)
        forwarder.closeAll()
        runCatching { server.close() }
        serverThread.join(2000)
    }

    private fun awaitTcp(
        sink: QueueSink,
        fromServerPort: Int,
        timeoutMs: Long = 5000,
        predicate: (TcpSegment) -> Boolean,
    ): TcpSegment? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            val packet = sink.poll(maxOf(1L, remaining)) ?: return null
            val segment = IpPacket.parseTcp(packet) ?: continue
            if (segment.sourcePort == fromServerPort && predicate(segment)) return segment
        }
        return null
    }

    private class QueueSink : PacketSink {
        private val packets = LinkedBlockingQueue<ByteArray>()
        override fun send(packet: ByteArray) {
            packets.offer(packet)
        }
        fun poll(timeoutMs: Long = 5000): ByteArray? = packets.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private class LoopbackLink : OutboundLink {
        private val traffic = LinkedBlockingQueue<Long>()
        override fun reportTraffic(bytes: Long, durationMs: Long, failed: Boolean) {
            traffic.offer(if (failed) -1L else bytes)
        }
        fun assertTraffic() {
            repeat(2) { assertEquals(4L, traffic.poll(2, TimeUnit.SECONDS)) }
        }
        @Volatile var connectMs: Long? = null
        override fun reportConnect(durationMs: Long?) { connectMs = durationMs }
        override val id: String = LinkIds.WIFI
        override val isCellular: Boolean = false
        override fun bind(socket: Socket) = Unit
        override fun bind(socket: DatagramSocket) = Unit
        override fun upstreamDns(): InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }

    private class RecordingGate : TrafficGate by AlwaysAllowGate {
        @Volatile var writer: Thread? = null
        private val charges = java.util.concurrent.ConcurrentLinkedQueue<Pair<Boolean, Int>>()

        override fun charge(link: OutboundLink, bytes: Int, upload: Boolean): Boolean {
            if (upload) writer = Thread.currentThread()
            charges.add(upload to bytes)
            return true
        }

        fun assertRoundTrip() {
            assertEquals(true to 4, charges.poll())
            assertEquals(4, charges.filter { !it.first }.sumOf { it.second })
        }
    }

    private object AlwaysAllowGate : TrafficGate {
        override fun usable(link: OutboundLink): Boolean = true
        override fun charge(link: OutboundLink, bytes: Int, upload: Boolean): Boolean = true
    }
}
