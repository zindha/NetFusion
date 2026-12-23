package com.dzynova.netfusion.vpn

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class FlowKey(
    val source: InetAddress,
    val sourcePort: Int,
    val destination: InetAddress,
    val destinationPort: Int,
    val protocol: Int,
) {
    val virtualDns: Boolean get() = destinationPort == VpnConstants.DNS_PORT &&
        (destination == VpnConstants.DNS4 || destination == VpnConstants.DNS6)

    fun target(link: OutboundLink): InetAddress = if (virtualDns) link.upstreamDns() else destination
}

// Socket.connect treats zero as unlimited, so signal an exhausted deadline separately.
internal fun connectTimeoutMs(elapsedMs: Long, hasBackup: Boolean): Int? {
    val remaining = 15_000L - elapsedMs
    if (remaining <= 0) return null
    return if (hasBackup) minOf(5_000L, remaining).toInt() else remaining.toInt()
}

/**
 * One user-space TCP connection between an app on the TUN interface and a real socket
 * bound to the chosen link. The flow stays pinned after SYN-ACK; if that link
 * disappears the connection is reset and the app reconnects on a healthy link.
 */
class TcpFlow(
    val key: FlowKey,
    private val sink: PacketSink,
    link: OutboundLink,
    private val alternate: (OutboundLink) -> OutboundLink?,
    private val gate: TrafficGate,
    private val clientIsn: Long,
    private val clientWindow: Int,
    clientMss: Int?,
    private val identification: () -> Int,
    private val onClosed: (TcpFlow) -> Unit,
    serverIsn: Long = SecureRandom().nextLong() and MASK,
) {
    @Volatile private var link = link
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private val closed = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)
    private val outboundQueue = LinkedBlockingQueue<OutboundItem>()

    @Volatile private var socket: Socket? = null
    @Volatile private var established = false
    @Volatile private var writerThread: Thread? = null

    private val mss = (clientMss ?: DEFAULT_MSS).coerceIn(MIN_MSS, MAX_MSS)
    private val serverIsn = serverIsn and MASK
    private var serverSeq = u32(serverIsn + 1)
    private var clientExpected = u32(clientIsn + 1)
    private var peerWindow = clientWindow.coerceAtLeast(0)
    private var queuedBytes = 0
    private var unackedBytes = 0
    private val unacked = ArrayDeque<OutboundSegment>()
    private var synAckPacket: ByteArray? = null
    private var clientFinReceived = false
    private var serverFinSent = false
    private var serverFinAcked = false

    fun start() {
        val thread = Thread({ run() }, "vpn-tcp-${key.sourcePort}-${key.destinationPort}")
        thread.isDaemon = true
        thread.start()
    }

    fun close() = finish(sendRst = false)

    fun dropIfUnusable(isUsable: (OutboundLink) -> Boolean) {
        val current = link
        if (isUsable(current)) return
        lock.withLock {
            if (closed.get() || link !== current) return
            // Interrupt a pending connect so its worker can still try a fresh link.
            if (established) finish(sendRst = true) else runCatching { socket?.close() }
        }
    }

    fun onPacket(segment: TcpSegment) {
        lock.withLock {
            if (closed.get()) return
            if (segment.hasRst) {
                finishLocked(sendRst = false)
                return
            }
            if (segment.hasSyn && !segment.hasAck) {
                // Retransmitted SYN before the remote connect completed is ignored; after
                // establishment the cached SYN-ACK is resent instead of opening a second flow.
                if (established) synAckPacket?.let(sink::send)
                return
            }
            if (segment.hasAck) {
                peerWindow = segment.window
                processAckLocked(segment.acknowledgement)
                condition.signalAll()
            }
            if (!established) return

            val originalPayload = segment.payload
            val finSequence = u32(segment.sequence + originalPayload.size)
            var payload = originalPayload
            var sequence = segment.sequence
            if (payload.isNotEmpty()) {
                if (sequence != clientExpected) {
                    val ahead = (sequence - clientExpected) and MASK
                    if (ahead < HALF_RANGE) {
                        // Future bytes cannot be delivered in order yet. Acknowledge what
                        // is expected and let the app's TCP stack retransmit.
                        sendAckLocked()
                        return
                    }
                    val alreadySeen = (clientExpected - sequence) and MASK
                    if (alreadySeen >= payload.size.toLong()) {
                        sendAckLocked()
                        return
                    }
                    val skip = alreadySeen.toInt()
                    payload = payload.copyOfRange(skip, payload.size)
                    sequence = u32(sequence + skip)
                }
                val room = (MAX_CLIENT_BUFFER - queuedBytes).coerceAtLeast(0)
                if (payload.size > room) {
                    sendAckLocked()
                    return
                }
                outboundQueue.offer(OutboundItem.Data(payload))
                queuedBytes += payload.size
                clientExpected = u32(clientExpected + payload.size)
                sendAckLocked()
            }
            if (segment.hasFin && !clientFinReceived && finSequence == clientExpected) {
                clientFinReceived = true
                clientExpected = u32(clientExpected + 1)
                outboundQueue.offer(OutboundItem.Eof)
                sendAckLocked()
                condition.signalAll()
            }
        }
    }

    private fun connect(): Socket? {
        val start = System.nanoTime()
        var candidate = link
        for (attempt in 0..1) {
            val active = lock.withLock {
                if (closed.get()) return null
                link = candidate
                Socket().also { socket = it }
            }
            try {
                if (!gate.usable(candidate)) throw IOException("Link unavailable")
                val hasBackup = attempt == 0 && alternate(candidate) != null
                val target = key.target(link)
                candidate.bind(active)
                active.tcpNoDelay = true
                val address = InetSocketAddress(target, key.destinationPort)
                val started = System.nanoTime()
                val timeout = connectTimeoutMs(TimeUnit.NANOSECONDS.toMillis(started - start), hasBackup)
                    ?: throw IOException("Connect deadline expired")
                try {
                    active.connect(address, timeout)
                } catch (failure: SocketTimeoutException) {
                    if (!closed.get()) candidate.reportConnect(null)
                    throw failure
                }
                val duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                lock.withLock {
                    if (closed.get()) return null
                    if (active.isClosed || !gate.usable(candidate)) throw IOException("Link lost during setup")
                    candidate.reportConnect(duration)
                    established = true
                    sendSynAckLocked()
                }
                return active
            } catch (failure: IOException) {
                runCatching { active.close() }
                if (closed.get()) return null
                if (!established && failure !is SocketTimeoutException && gate.usable(candidate)) {
                    candidate.reportTraffic(0, 0, true)
                }
                if (established || attempt != 0 || System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(15)) {
                    throw failure
                }
                candidate = alternate(candidate) ?: throw failure
            }
        }
        return null
    }

    private fun run() {
        try {
            val active = connect() ?: return
            val output = active.getOutputStream()
            val input = active.getInputStream()
            startWriter(output)

            val buffer = ByteArray(mss)
            val download = RelaySampler()
            while (!closed.get()) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                var offset = 0
                while (offset < read && !closed.get()) {
                    val size = minOf(read - offset, mss)
                    val chunk = buffer.copyOfRange(offset, offset + size)
                    if (!gate.charge(link, chunk.size, upload = false)) {
                        finish(sendRst = true)
                        return
                    }
                    if (!sendData(chunk)) {
                        finish(sendRst = true)
                        return
                    }
                    download.delivered(link, chunk.size)
                    offset += size
                }
            }
            if (closed.get()) return
            if (sendFin()) {
                lock.withLock {
                    val deadline = System.nanoTime() + FIN_LINGER_NANOS
                    while (!closed.get() && !clientFinReceived) {
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0L) break
                        condition.awaitNanos(remaining)
                    }
                }
            }
        } catch (_: IOException) {
            if (!closed.get()) {
                finish(sendRst = true, failed = established)
            }
        } catch (_: SecurityException) {
            finish(sendRst = true)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            finish(sendRst = false)
        } finally {
            finish(sendRst = false)
        }
    }

    private fun startWriter(output: OutputStream) {
        val upload = RelaySampler()
        val thread = Thread({
            try {
                while (!closed.get()) {
                    val item = outboundQueue.take()
                    if (closed.get()) return@Thread
                    when (item) {
                        is OutboundItem.Data -> {
                            if (!gate.charge(link, item.bytes.size, upload = true)) {
                                finish(sendRst = true)
                                return@Thread
                            }
                            try {
                                output.write(item.bytes)
                                output.flush()
                                upload.delivered(link, item.bytes.size)
                            } catch (_: IOException) {
                                finish(sendRst = true, failed = true)
                                return@Thread
                            }
                            lock.withLock {
                                val before = MAX_CLIENT_BUFFER - queuedBytes
                                queuedBytes = (queuedBytes - item.bytes.size).coerceAtLeast(0)
                                val after = MAX_CLIENT_BUFFER - queuedBytes
                                if (!closed.get() && after - before >= WINDOW_UPDATE_THRESHOLD) {
                                    sendAckLocked()
                                }
                                condition.signalAll()
                            }
                        }
                        OutboundItem.Eof -> {
                            runCatching {
                                output.flush()
                                socket?.shutdownOutput()
                            }
                            return@Thread
                        }
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "vpn-tcp-writer-${key.sourcePort}-${key.destinationPort}")
        writerThread = thread
        thread.isDaemon = true
        thread.start()
    }

    private fun sendSynAckLocked() {
        val packet = IpPacket.buildTcp(
            source = key.destination,
            destination = key.source,
            sourcePort = key.destinationPort,
            destinationPort = key.sourcePort,
            sequence = serverIsn,
            acknowledgement = clientExpected,
            flags = TcpFlags.SYN or TcpFlags.ACK,
            window = MAX_WINDOW,
            payload = ByteArray(0),
            identification = identification(),
            mss = MAX_MSS,
        )
        synAckPacket = packet
        sink.send(packet)
    }

    private fun sendAckLocked() {
        val window = (MAX_CLIENT_BUFFER - queuedBytes).coerceIn(0, MAX_WINDOW)
        sendTcpLocked(
            sequence = serverSeq,
            acknowledgement = clientExpected,
            flags = TcpFlags.ACK,
            payload = ByteArray(0),
            window = window,
        )
    }

    private fun sendTcpLocked(
        sequence: Long,
        acknowledgement: Long,
        flags: Int,
        payload: ByteArray,
        window: Int = MAX_WINDOW,
    ) {
        sink.send(
            IpPacket.buildTcp(
                source = key.destination,
                destination = key.source,
                sourcePort = key.destinationPort,
                destinationPort = key.sourcePort,
                sequence = sequence,
                acknowledgement = acknowledgement,
                flags = flags,
                window = window,
                payload = payload,
                identification = identification(),
            ),
        )
    }

    private fun sendData(chunk: ByteArray): Boolean {
        lock.withLock {
            if (closed.get()) return false
            val start = System.nanoTime()
            while (!closed.get() && !fitsWindowLocked(chunk.size)) {
                resendOldLocked()
                if (closed.get()) return false
                if (System.nanoTime() - start > SEND_TIMEOUT_NANOS) return false
                condition.awaitNanos(50_000_000L)
            }
            if (closed.get()) return false
            val segment = OutboundSegment(
                sequence = serverSeq,
                payload = chunk,
                isFin = false,
                sentAt = System.nanoTime(),
                retries = 0,
            )
            serverSeq = u32(serverSeq + chunk.size)
            unacked.addLast(segment)
            unackedBytes += chunk.size
            transmitLocked(segment)
            return true
        }
    }

    private fun sendFin(): Boolean {
        lock.withLock {
            if (closed.get()) return false
            val start = System.nanoTime()
            while (!closed.get() && !fitsWindowLocked(1)) {
                resendOldLocked()
                if (closed.get()) return false
                if (System.nanoTime() - start > SEND_TIMEOUT_NANOS) return false
                condition.awaitNanos(50_000_000L)
            }
            if (closed.get()) return false
            val segment = OutboundSegment(
                sequence = serverSeq,
                payload = ByteArray(0),
                isFin = true,
                sentAt = System.nanoTime(),
                retries = 0,
            )
            serverSeq = u32(serverSeq + 1)
            serverFinSent = true
            unacked.addLast(segment)
            unackedBytes += 1
            transmitLocked(segment)

            val deadline = System.nanoTime() + FIN_ACK_TIMEOUT_NANOS
            while (!closed.get() && !serverFinAcked) {
                resendOldLocked()
                if (closed.get()) return false
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return false
                condition.awaitNanos(minOf(remaining, 100_000_000L))
            }
            return !closed.get() && serverFinAcked
        }
    }

    private fun fitsWindowLocked(bytes: Int): Boolean {
        val window = minOf(peerWindow.toLong(), MAX_IN_FLIGHT.toLong())
        return window > 0L && unackedBytes.toLong() + bytes <= window
    }

    private fun resendOldLocked() {
        val now = System.nanoTime()
        for (segment in unacked) {
            if (now - segment.sentAt >= RETRANSMIT_NANOS) {
                if (segment.retries >= MAX_RETRIES) {
                    finishLocked(sendRst = true)
                    return
                }
                segment.retries++
                segment.sentAt = now
                transmitLocked(segment)
            }
        }
    }

    private fun transmitLocked(segment: OutboundSegment) {
        val flags = if (segment.isFin) {
            TcpFlags.FIN or TcpFlags.ACK
        } else {
            TcpFlags.PSH or TcpFlags.ACK
        }
        sendTcpLocked(
            sequence = segment.sequence,
            acknowledgement = clientExpected,
            flags = flags,
            payload = segment.payload,
        )
    }

    private fun processAckLocked(acknowledgement: Long) {
        var progressed = false
        while (unacked.isNotEmpty()) {
            val head = unacked.first()
            val length = head.payload.size.toLong() + if (head.isFin) 1L else 0L
            val difference = (acknowledgement - head.sequence) and MASK
            if (difference == 0L || difference >= HALF_RANGE) break
            if (difference >= length) {
                unacked.removeFirst()
                unackedBytes -= length.toInt()
                if (head.isFin) serverFinAcked = true
                progressed = true
                continue
            }
            if (!head.isFin && difference < head.payload.size) {
                val cut = difference.toInt()
                val remaining = head.payload.copyOfRange(cut, head.payload.size)
                unacked.removeFirst()
                unacked.addFirst(
                    OutboundSegment(
                        sequence = u32(head.sequence + difference),
                        payload = remaining,
                        isFin = false,
                        sentAt = head.sentAt,
                        retries = head.retries,
                    ),
                )
                unackedBytes -= cut
                progressed = true
            }
            break
        }
        if (progressed) condition.signalAll()
    }

    private fun finish(sendRst: Boolean, failed: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        if (failed) link.reportTraffic(0, 0, true)
        lock.withLock {
            if (sendRst) {
                runCatching {
                    // RST is sent even before SYN-ACK if the outbound connect failed.
                    sendTcpLocked(
                        sequence = if (established) serverSeq else serverIsn,
                        acknowledgement = clientExpected,
                        flags = TcpFlags.RST or TcpFlags.ACK,
                        payload = ByteArray(0),
                        window = 0,
                    )
                }
            }
            condition.signalAll()
        }
        runCatching { socket?.close() }
        outboundQueue.clear()
        writerThread?.interrupt()
        if (notified.compareAndSet(false, true)) onClosed(this)
    }

    private fun finishLocked(sendRst: Boolean) {
        lock.withLock { finish(sendRst) }
    }

    private sealed interface OutboundItem {
        data class Data(val bytes: ByteArray) : OutboundItem
        data object Eof : OutboundItem
    }

    private data class OutboundSegment(
        val sequence: Long,
        val payload: ByteArray,
        val isFin: Boolean,
        var sentAt: Long,
        var retries: Int,
    )

    private companion object {
        const val MASK = 0xFFFF_FFFFL
        const val HALF_RANGE = 0x8000_0000L
        const val MAX_CLIENT_BUFFER = 64 * 1024
        const val WINDOW_UPDATE_THRESHOLD = 16 * 1024
        const val MAX_IN_FLIGHT = 128 * 1024
        const val MAX_WINDOW = 65_535
        const val DEFAULT_MSS = 536
        const val MIN_MSS = 256
        const val MAX_MSS = 1400
        const val RETRANSMIT_NANOS = 1_000_000_000L
        const val FIN_ACK_TIMEOUT_NANOS = 20_000_000_000L
        const val SEND_TIMEOUT_NANOS = 30_000_000_000L
        const val FIN_LINGER_NANOS = 5_000_000_000L
        const val MAX_RETRIES = 12

        fun u32(value: Long): Long = value and MASK
    }
}
