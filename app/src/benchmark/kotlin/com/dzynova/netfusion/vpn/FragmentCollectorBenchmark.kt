package com.dzynova.netfusion.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM-only throughput probes for inbound IPv4 UDP reassembly. These run on the
 * desktop JVM and are NOT representative of on-device Android throughput.
 */
class FragmentCollectorBenchmark {

    private val clientIp = IpPacket.addressOf("10.111.0.2")
    private val serverIp = IpPacket.addressOf("93.184.216.34")

    /** Builds a two-fragment 4KB datagram, like an app sending a large UDP payload. */
    private fun fragmentedPair(id: Int, mtu: Int = 1500): List<Pair<ByteArray, Ipv4Header>> {
        val full = IpPacket.buildUdp(clientIp, serverIp, 41000, 53, ByteArray(4000), id)
        val packet = IpPacket.fragmentUdp(full, mtu)
        return packet.map { it to requireNotNull(IpPacket.parseIpv4(it)) }
    }

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        repeat(1_000) { block() }
        val runs = 5_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("FragmentCollectorBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `fragment reassembly stays fast`() {
        val pairs = (0 until 120).map { fragmentedPair(it)[0] }
        measure("reassembly(pair)", 5_000) {
            val collector = FragmentCollector()
            pairs.forEach { pair ->
                assertNull(collector.offer(pair.first, pair.second))
            }
            // Complete one assembly by feeding every fragment of a fresh datagram.
            val fresh = fragmentedPair(999)
            fresh.dropLast(1).forEach { assertNull(collector.offer(it.first, it.second)) }
            assertNotNull(collector.offer(fresh.last().first, fresh.last().second))
        }
    }

    @Test fun `expire sweep stays fast under a full table`() {
        val collector = FragmentCollector()
        repeat(128) { id ->
            val pair = fragmentedPair(id)
            collector.offer(pair[0].first, pair[0].second)
        }
        val pastTimeout = System.currentTimeMillis() + 60_000
        measure("expire(128)", 10_000) {
            collector.expire(pastTimeout)
        }
    }

    @Test fun `assembled payloads match the original datagram`() {
        val collector = FragmentCollector()
        val original = IpPacket.buildUdp(clientIp, serverIp, 41000, 53, ByteArray(4000) { 7 }, 42)
        val fragments = IpPacket.fragmentUdp(original, 1500)
        fragments.dropLast(1).forEach { collector.offer(it, requireNotNull(IpPacket.parseIpv4(it))) }
        val assembled = requireNotNull(collector.offer(fragments.last(), requireNotNull(IpPacket.parseIpv4(fragments.last()))))
        assertEquals(original.size, assembled.size)
        // Data bytes after the 28-byte combined IP+UDP header must match.
        for (i in 28 until original.size) {
            assertEquals(original[i], assembled[i])
        }
    }
}
