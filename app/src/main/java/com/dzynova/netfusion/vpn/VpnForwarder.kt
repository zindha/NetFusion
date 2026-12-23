package com.dzynova.netfusion.vpn

import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

object VpnConstants {
    val DNS4: InetAddress = InetAddress.getByName("10.111.0.53")
    val DNS6: InetAddress = InetAddress.getByName("fd00:111::53")
    const val DNS_PORT = 53
    const val MTU = 1500
}

/** Demultiplex unfragmented IPv4 and IPv6 traffic. Both families pin flows after setup. */
class VpnForwarder(
    private val sink: PacketSink,
    private val selectLink: (FlowKey) -> OutboundLink?,
    private val trafficGate: TrafficGate,
    private val alternate: (OutboundLink) -> OutboundLink? = { null },
) {
    private val tcpFlows = ConcurrentHashMap<FlowKey, TcpFlow>()
    private val udpFlows = ConcurrentHashMap<FlowKey, UdpFlow>()
    private val ipIdentification = AtomicInteger(1)
    private val fragments = FragmentCollector()

    fun handlePacket(packet: ByteArray, length: Int) {
        if (length <= 0 || length > packet.size) return
        val ip4 = IpPacket.parseIpv4(packet, 0, length)
        if (ip4 != null && (ip4.moreFragments || ip4.fragmentOffset != 0)) {
            val assembled = fragments.offer(packet.copyOf(length), ip4) ?: return
            val ip = IpPacket.parseIp(assembled, 0, assembled.size) ?: return
            when (ip.protocol) {
                IpPacket.PROTOCOL_TCP -> handleTcp(assembled, assembled.size, ip)
                IpPacket.PROTOCOL_UDP -> handleUdp(assembled, assembled.size, ip)
                else -> Unit
            }
            return
        }
        val ip = IpPacket.parseIp(packet, 0, length) ?: return
        when (ip.protocol) {
            IpPacket.PROTOCOL_TCP -> handleTcp(packet, length, ip)
            IpPacket.PROTOCOL_UDP -> handleUdp(packet, length, ip)
            else -> Unit
        }
    }

    fun closeAll() {
        val tcp = tcpFlows.values.toList()
        tcpFlows.clear()
        tcp.forEach { it.close() }
        val udp = udpFlows.values.toList()
        udpFlows.clear()
        udp.forEach { it.close() }
    }

    /**
     * Tears down flows pinned to links that are no longer usable (link lost, disabled,
     * consent withdrawn, or budget spent). TCP flows receive a reset so the app opens a
     * fresh connection on a healthy link; UDP flows simply expire so the next datagram
     * re-runs link selection.
     */
    fun dropUnusableLinks(isUsable: (OutboundLink) -> Boolean) {
        tcpFlows.values.forEach { it.dropIfUnusable(isUsable) }
        val staleUdp = udpFlows.values.filter { !isUsable(it.link) }
        staleUdp.forEach { flow ->
            udpFlows.remove(flow.key, flow)
            flow.close()
        }
    }

    private fun handleTcp(packet: ByteArray, length: Int, ip: IpHeader) {
        val segment = IpPacket.parseTcp(packet, ip) ?: return
        val key = FlowKey(
            source = ip.source,
            sourcePort = segment.sourcePort,
            destination = ip.destination,
            destinationPort = segment.destinationPort,
            protocol = IpPacket.PROTOCOL_TCP,
        )
        val existing = tcpFlows[key]
        if (existing != null) {
            existing.onPacket(segment)
            return
        }
        if (segment.hasSyn && !segment.hasAck) {
            val link = selectLink(key)
            if (link == null) {
                if (ip.destination is Inet6Address) Ipv6Reject.unreachable(packet, 0, length)?.let(sink::send)
                else sendReset(key, segment)
                return
            }
            val flow = TcpFlow(
                key = key,
                sink = sink,
                link = link,
                gate = trafficGate,
                alternate = alternate,
                clientIsn = segment.sequence,
                clientWindow = segment.window,
                clientMss = segment.mss,
                identification = ::nextIdentification,
                onClosed = { closed -> tcpFlows.remove(key, closed) },
            )
            tcpFlows[key] = flow
            flow.start()
        } else if (!segment.hasRst) {
            sendReset(key, segment)
        }
    }

    private fun handleUdp(packet: ByteArray, length: Int, ip: IpHeader) {
        val datagram = IpPacket.parseUdp(packet, ip) ?: return
        val key = FlowKey(
            source = ip.source,
            sourcePort = datagram.sourcePort,
            destination = ip.destination,
            destinationPort = datagram.destinationPort,
            protocol = IpPacket.PROTOCOL_UDP,
        )
        val existing = udpFlows[key]
        if (existing != null) {
            existing.onPacket(datagram.payload)
            return
        }
        val primary = selectLink(key)
        if (primary == null) {
            if (ip.destination is Inet6Address) Ipv6Reject.unreachable(packet, 0, length)?.let(sink::send)
            return
        }
        if (startUdp(key, primary, datagram.payload)) return
        val backup = alternate(primary) ?: return
        startUdp(key, backup, datagram.payload)
    }

    // Only socket setup can be retried. Once queued, delivery is uncertain.
    private fun startUdp(key: FlowKey, link: OutboundLink, payload: ByteArray): Boolean {
        if (!trafficGate.usable(link)) return false
        val flow = runCatching {
            UdpFlow(
                key = key,
                sink = sink,
                link = link,
                gate = trafficGate,
                identification = ::nextIdentification,
                onClosed = { closed -> udpFlows.remove(key, closed) },
            )
        }.getOrNull() ?: return false
        udpFlows[key] = flow
        if (!flow.start()) {
            udpFlows.remove(key, flow)
            return false
        }
        flow.onPacket(payload)
        return true
    }

    private fun sendReset(key: FlowKey, incoming: TcpSegment) {
        val sequence: Long
        val acknowledgement: Long
        val flags: Int
        if (incoming.hasAck) {
            sequence = incoming.acknowledgement
            acknowledgement = 0
            flags = TcpFlags.RST
        } else {
            val consumed = incoming.payload.size.toLong() +
                (if (incoming.hasSyn) 1L else 0L) +
                (if (incoming.hasFin) 1L else 0L)
            sequence = 0
            acknowledgement = (incoming.sequence + consumed) and 0xFFFF_FFFFL
            flags = TcpFlags.RST or TcpFlags.ACK
        }
        val packet = IpPacket.buildTcp(
            source = key.destination,
            destination = key.source,
            sourcePort = key.destinationPort,
            destinationPort = key.sourcePort,
            sequence = sequence,
            acknowledgement = acknowledgement,
            flags = flags,
            window = 0,
            payload = ByteArray(0),
            identification = nextIdentification(),
        )
        sink.send(packet)
    }

    private fun nextIdentification(): Int = ipIdentification.getAndIncrement() and 0xFFFF
}
