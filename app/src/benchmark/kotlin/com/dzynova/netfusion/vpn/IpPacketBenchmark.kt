package com.dzynova.netfusion.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * JVM-only throughput probes for the per-packet relay hot path. These run on the
 * desktop JVM and are NOT representative of on-device Android throughput.
 *
 * Each test measures operations per second and enforces a generous floor so a
 * severe regression shows up in the normal `gradlew test` run. Absolute numbers
 * are informational and vary by machine.
 */
class IpPacketBenchmark {

    private val clientIp = IpPacket.addressOf("10.111.0.2")
    private val serverIp = IpPacket.addressOf("93.184.216.34")
    private val payload = ByteArray(1460) { (it % 251).toByte() }

    private fun measure(label: String, floorOpsPerSecond: Long, block: () -> Unit): Long {
        // Warm up the JIT so the steady-state number is measured.
        repeat(2_000) { block() }
        val runs = 20_000
        val start = System.nanoTime()
        repeat(runs) { block() }
        val elapsedNanos = System.nanoTime() - start
        val opsPerSecond = runs * 1_000_000_000L / elapsedNanos.coerceAtLeast(1)
        println("IpPacketBenchmark $label: $opsPerSecond ops/s")
        assert(opsPerSecond >= floorOpsPerSecond) {
            "$label regressed: $opsPerSecond ops/s is below the $floorOpsPerSecond floor."
        }
        return opsPerSecond
    }

    @Test fun `build udp stays fast at tunnel mtu`() {
        measure("buildUdp(1460B)", 50_000) {
            IpPacket.buildUdp(clientIp, serverIp, 40000, 443, payload, 7)
        }
    }

    @Test fun `parse udp round trip stays fast at tunnel mtu`() {
        val packet = IpPacket.buildUdp(clientIp, serverIp, 40000, 443, payload, 7)
        measure("parseUdp(1460B)", 50_000) {
            assertNotNull(IpPacket.parseUdp(packet))
        }
    }

    @Test fun `build tcp stays fast at tunnel mtu`() {
        measure("buildTcp(1460B)", 50_000) {
            IpPacket.buildTcp(
                clientIp, serverIp, 40000, 443, 1000, 2000,
                TcpFlags.ACK, 65535, payload, 7,
            )
        }
    }

    @Test fun `parse ipv4 header stays fast`() {
        val packet = IpPacket.buildUdp(clientIp, serverIp, 40000, 443, payload, 7)
        measure("parseIpv4(1500B)", 100_000) {
            assertNotNull(IpPacket.parseIpv4(packet))
        }
    }

    @Test fun `transport checksum stays fast at tunnel mtu`() {
        val packet = IpPacket.buildUdp(clientIp, serverIp, 40000, 443, payload, 7)
        measure("checksum(1480B)", 100_000) {
            IpPacket.checksum(packet, 0, packet.size - 20, 0)
        }
    }

    @Test fun `fragment udp stays fast at tunnel mtu`() {
        val big = IpPacket.buildUdp(clientIp, serverIp, 40000, 443, ByteArray(8000), 9)
        measure("fragmentUdp(8020B)", 5_000) {
            IpPacket.fragmentUdp(big, 1500)
        }
    }

    @Test fun `rebuilt packets keep their checksums valid`() {
        val packet = IpPacket.buildUdp(clientIp, serverIp, 40000, 443, payload, 7)
        assertEquals(0, IpPacket.checksum(packet, 0, 20, 0))
        val segment = IpPacket.buildTcp(
            clientIp, serverIp, 40000, 443, 1, 2, TcpFlags.SYN, 1024,
            payload, 7, mss = 1400,
        )
        assertEquals(0, IpPacket.checksum(segment, 0, 20, 0))
    }
}
