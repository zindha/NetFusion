package com.dzynova.netfusion.vpn

import com.dzynova.netfusion.download.AppSettings
import com.dzynova.netfusion.model.LinkIds
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket

/** A virtual resolver can proxy a DNS message across address families. */
internal data class RouteFamilies(val ipv4: Boolean, val ipv6: Boolean) {
    fun supports(key: FlowKey): Boolean = when {
        key.virtualDns -> ipv4 || ipv6
        key.destination is Inet6Address -> ipv6
        else -> ipv4
    }

    fun resolver(servers: List<InetAddress>, preferV6: Boolean): InetAddress {
        val usable = servers.filter {
            !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isMulticastAddress &&
                (if (it is Inet6Address) ipv6 else ipv4)
        }
        return usable.firstOrNull { (it is Inet6Address) == preferV6 } ?: usable.firstOrNull()
            ?: InetAddress.getByName(if (ipv4) "1.1.1.1" else "2606:4700:4700::1111")
    }
}

/** A live link an outbound relay socket can be bound to. */
interface OutboundLink {
    val id: String
    val isCellular: Boolean
    fun bind(socket: Socket)
    fun bind(socket: DatagramSocket)
    fun upstreamDns(): InetAddress
    /** Time spent in Socket.connect, or null for a timeout. */
    fun reportConnect(durationMs: Long?)
    /** Passive relay bytes and outcome for this link; implementations may ignore it. */
    fun reportTraffic(bytes: Long, durationMs: Long, failed: Boolean) = Unit
}

/** Destination of a packet sink (the TUN writer or a test queue). */
interface PacketSink {
    fun send(packet: ByteArray)
}

/**
 * Applies link policy, shared speed caps, the daily cellular budget, and traffic counting
 * for relayed payload bytes.
 */
interface TrafficGate {
    /** False when the pinned link was removed, disabled, or lost cellular consent. */
    fun usable(link: OutboundLink): Boolean

    /**
     * Blocks for the shared speed cap, rechecks policy, and atomically charges [bytes]
     * against the daily cellular budget. Returns false when the traffic must not be sent.
     */
    fun charge(link: OutboundLink, bytes: Int, upload: Boolean): Boolean
}

data class RoutingCandidate(val id: String, val isCellular: Boolean)

/**
 * Pure link-policy rules shared by the VPN relay and its tests.
 *
 * BOOST mode (the default `cellularBoostOnly = true`) keeps other apps on fixed links
 * whenever one is usable; cellular is a fallback only when no fixed link works. ALWAYS
 * mode with cellular consent makes every eligible link available to the selector.
 * Cellular always needs consent and must be inside its daily budget.
 */
object RoutingPolicy {
    fun candidates(
        links: List<RoutingCandidate>,
        settings: AppSettings,
        cellularBytesToday: Long,
    ): List<RoutingCandidate> {
        val withinBudget = settings.cellularDailyBudgetBytes
            ?.let { cellularBytesToday < it } ?: true
        val eligible = links
            .filter { settings.isEnabled(it.id) }
            .filter { candidate ->
                !candidate.isCellular ||
                    (settings.cellularConsent && withinBudget)
            }
        if (eligible.isEmpty()) return emptyList()
        if (!settings.cellularBoostOnly) return eligible
        val fixed = eligible.filter { !it.isCellular }
        return fixed.ifEmpty { eligible.filter { it.isCellular } }
    }

    fun priority(id: String): Int = when (id) {
        LinkIds.WIFI -> 0
        LinkIds.ETHERNET -> 1
        LinkIds.CELLULAR -> 2
        else -> 3
    }
}

/** Human-readable status line for the Fusion Routing foreground notification. */
object RoutingStatus {
    fun text(
        links: List<RoutingCandidate>,
        labels: Map<String, String>,
        settings: AppSettings,
        cellularBytesToday: Long,
    ): String {
        val ordered = links.sortedBy { RoutingPolicy.priority(it.id) }
        val allowedIds = RoutingPolicy.candidates(ordered, settings, cellularBytesToday)
            .map { it.id }
            .toSet()
        val allowedLabels = ordered
            .filter { it.id in allowedIds }
            .mapNotNull { labels[it.id] }
        val base = if (allowedLabels.isEmpty()) {
            "Waiting for an enabled link"
        } else {
            "Using ${allowedLabels.joinToString(" + ")} · local only"
        }
        val cellular = ordered.firstOrNull { it.isCellular } ?: return base
        val note = when {
            !settings.isEnabled(cellular.id) -> "mobile disabled"
            !settings.cellularConsent -> "mobile consent off"
            settings.cellularDailyBudgetBytes
                ?.let { cellularBytesToday >= it } == true -> "mobile budget reached"
            cellular.id !in allowedIds -> "mobile standby"
            else -> null
        }
        return if (note == null) base else "$base · $note"
    }
}
