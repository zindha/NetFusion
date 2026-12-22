package com.dzynova.netfusion.vpn

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One UDP flow pinned to [link]. A flow lives for a single 5-tuple and expires after a
 * minute of inactivity; a new flow re-runs link selection. DNS sent to the virtual resolver
 * address is rewritten to the pinned link's resolver, and replies are re-addressed back to
 * the virtual address so the app sees the server it originally queried.
 */
class UdpFlow(
    val key: FlowKey,
    private val sink: PacketSink,
    val link: OutboundLink,
    private val gate: TrafficGate,
    private val identification: () -> Int,
    private val onClosed: (UdpFlow) -> Unit,
) {
    private val socket = DatagramSocket(null)
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val closed = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)

    @Volatile private var lastActive = System.nanoTime()

    fun start(): Boolean {
        return try {
            link.bind(socket)
            val target = destination()
            socket.connect(InetSocketAddress(target.first, target.second))
            socket.soTimeout = 500
            startThreads()
            true
        } catch (_: IOException) {
            finish()
            false
        } catch (_: SecurityException) {
            finish()
            false
        }
    }

    fun close() = finish()

    fun onPacket(payload: ByteArray) {
        if (closed.get()) return
        if (payload.isEmpty() || payload.size > MAX_PAYLOAD) return
        lastActive = System.nanoTime()
        if (queue.size < MAX_QUEUED_DATAGRAMS) {
            queue.offer(payload.copyOf())
        }
    }

    private fun destination(): Pair<java.net.InetAddress, Int> {
        if (key.destination == VpnConstants.VIRTUAL_DNS_ADDRESS &&
            key.destinationPort == VpnConstants.DNS_PORT
        ) {
            return link.upstreamDns() to VpnConstants.DNS_PORT
        }
        return IpPacket.toInet4(key.destination) to key.destinationPort
    }

    private fun startThreads() {
        val writer = Thread({
            try {
                while (!closed.get()) {
                    val payload = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    if (System.nanoTime() - lastActive > IDLE_NANOS) {
                        finish()
                        return@Thread
                    }
                    if (!gate.charge(link, payload.size, upload = true)) {
                        finish()
                        return@Thread
                    }
                    try {
                        socket.send(DatagramPacket(payload, payload.size))
                        lastActive = System.nanoTime()
                    } catch (_: IOException) {
                        finish()
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "vpn-udp-writer-${key.sourcePort}-${key.destinationPort}")
        writer.isDaemon = true
        writer.start()

        val receiver = Thread({
            val buffer = ByteArray(RECEIVE_BUFFER)
            val packet = DatagramPacket(buffer, buffer.size)
            while (!closed.get()) {
                try {
                    socket.receive(packet)
                    lastActive = System.nanoTime()
                    val length = packet.length
                    if (length > MAX_PAYLOAD || length <= 0) continue
                    val payload = buffer.copyOfRange(0, length)
                    if (!gate.usable(link) || !gate.charge(link, length, upload = false)) {
                        finish()
                        return@Thread
                    }
                    val response = IpPacket.buildUdp(
                        source = key.destination,
                        destination = key.source,
                        sourcePort = key.destinationPort,
                        destinationPort = key.sourcePort,
                        payload = payload,
                        identification = identification(),
                    )
                    sink.send(response)
                } catch (_: SocketTimeoutException) {
                    if (System.nanoTime() - lastActive > IDLE_NANOS) {
                        finish()
                        return@Thread
                    }
                } catch (_: IOException) {
                    if (!closed.get()) finish()
                    return@Thread
                }
            }
        }, "vpn-udp-receiver-${key.sourcePort}-${key.destinationPort}")
        receiver.isDaemon = true
        receiver.start()
    }

    private fun finish() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket.close() }
        queue.clear()
        if (notified.compareAndSet(false, true)) onClosed(this)
    }

    private companion object {
        const val MAX_PAYLOAD = 1400
        const val RECEIVE_BUFFER = 2048
        const val MAX_QUEUED_DATAGRAMS = 64
        const val IDLE_NANOS = 60_000_000_000L
    }
}
