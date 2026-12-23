package com.dzynova.netfusion.vpn

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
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
    private val idleTimeoutMs: Int = 60_000,
) {
    private val socket = DatagramSocket(null)
    private val queue = ArrayBlockingQueue<ByteArray>(MAX_QUEUED_DATAGRAMS)
    private val idleNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMs.toLong())
    @Volatile private var writerThread: Thread? = null
    private val closed = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)
    private val upload = RelaySampler()
    private val download = RelaySampler()

    @Volatile private var lastActive = System.nanoTime()

    fun start(): Boolean {
        return try {
            link.bind(socket)
            socket.connect(InetSocketAddress(key.target(link), key.destinationPort))
            socket.soTimeout = idleTimeoutMs
            startThreads()
            true
        } catch (_: IOException) {
            finish(failed = true)
            false
        } catch (_: SecurityException) {
            finish()
            false
        }
    }

    fun close() = finish()

    /** Takes ownership of the independent payload allocated by IpPacket.parseUdp. */
    fun onPacket(payload: ByteArray) {
        if (closed.get()) return
        // Reassembly upstream can deliver full datagrams, not just tunnel-sized ones.
        if (payload.isEmpty() || payload.size > MAX_DATAGRAM) return
        lastActive = System.nanoTime()
        queue.offer(payload)
    }

    private fun startThreads() {
        val writer = Thread({
            try {
                while (!closed.get()) {
                    val payload = queue.take()
                    if (closed.get()) return@Thread
                    if (!gate.charge(link, payload.size, upload = true)) {
                        finish()
                        return@Thread
                    }
                    try {
                        socket.send(DatagramPacket(payload, payload.size))
                        lastActive = System.nanoTime()
                        upload.delivered(link, payload.size)
                    } catch (_: IOException) {
                        finish(failed = true)
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "vpn-udp-writer-${key.sourcePort}-${key.destinationPort}")
        writerThread = writer
        writer.isDaemon = true
        writer.start()

        val receiver = Thread({
            val buffer = ByteArray(RECEIVE_BUFFER)
            val packet = DatagramPacket(buffer, buffer.size)
            var timeoutMs = idleTimeoutMs
            while (!closed.get()) {
                try {
                    packet.length = buffer.size
                    socket.receive(packet)
                    lastActive = System.nanoTime()
                    if (timeoutMs != idleTimeoutMs) {
                        timeoutMs = idleTimeoutMs
                        socket.soTimeout = timeoutMs
                    }
                    val length = packet.length
                    if (length > MAX_DATAGRAM || length <= 0) continue
                    if (!gate.usable(link) || !gate.charge(link, length, upload = false)) {
                        finish()
                        return@Thread
                    }
                    val response = IpPacket.buildUdp(
                        source = key.destination,
                        destination = key.source,
                        sourcePort = key.destinationPort,
                        destinationPort = key.sourcePort,
                        payload = buffer,
                        payloadLength = length,
                        identification = identification(),
                    )
                    // IPv6 replies stay whole; the relay caps them below the MTU.
                    if (key.destination is java.net.Inet4Address) {
                        for (fragment in IpPacket.fragmentUdp(response)) sink.send(fragment)
                    } else {
                        sink.send(response)
                    }
                    download.delivered(link, length)
                } catch (_: SocketTimeoutException) {
                    // Outgoing datagrams can extend the idle deadline during receive().
                    val remaining = idleNanos - (System.nanoTime() - lastActive)
                    if (remaining <= 0) {
                        finish()
                        return@Thread
                    }
                    timeoutMs = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
                    if (closed.get()) return@Thread
                    try {
                        socket.soTimeout = timeoutMs
                    } catch (_: IOException) {
                        finish()
                        return@Thread
                    }
                } catch (_: IOException) {
                    finish(failed = true)
                    return@Thread
                }
            }
        }, "vpn-udp-receiver-${key.sourcePort}-${key.destinationPort}")
        receiver.isDaemon = true
        receiver.start()
    }

    private fun finish(failed: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        if (failed) link.reportTraffic(0, 0, true)
        runCatching { socket.close() }
        writerThread?.interrupt()
        queue.clear()
        if (notified.compareAndSet(false, true)) onClosed(this)
    }

    private companion object {
        const val MAX_DATAGRAM = 65_507
        const val RECEIVE_BUFFER = 65_600
        const val MAX_QUEUED_DATAGRAMS = 64
    }
}
