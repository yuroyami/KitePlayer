@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.TransportStats
import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.io.hostAddresses
import io.github.yuroyami.kiteplayer.io.listenUdp
import io.github.yuroyami.kiteplayer.io.openUdp
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** What a receiver counted so far, for tests and diagnostics. */
internal class SrtStats(
    val received: Long,
    val retransmitted: Long,
    val lost: Long,
    val recovered: Long,
    val skipped: Long,
    val undecryptable: Long,
    val naks: Long,
)

/**
 * The receiving side of one SRT connection, after its handshake. [run] owns the socket: it reads
 * packets, puts the payload in sequence order, asks for lost packets again with NAKs, gives up on
 * a packet once it is later than the latency allows, and answers with ACKs and keepalives. The
 * payload goes to [output] as one byte array per packet.
 */
internal class SrtReceiver(
    private val connection: Connection,
    private val socketId: Int,
    private val peerSocketId: Int,
    firstSequence: Int,
    private val keys: PayloadKeys?,
    private val passphrase: String?,
    private val latency: Duration,
    private val started: TimeMark,
    private val conclusionReply: ByteArray?,
) {
    val output: Channel<ByteArray> = Channel(QUEUE_PACKETS, BufferOverflow.DROP_OLDEST)

    private val closed = AtomicBoolean(false)

    // Counters that tests read from another thread.
    private val received = AtomicLong(0L)
    private val retransmitted = AtomicLong(0L)
    private val lost = AtomicLong(0L)
    private val recovered = AtomicLong(0L)
    private val skipped = AtomicLong(0L)
    private val undecryptable = AtomicLong(0L)
    private val naks = AtomicLong(0L)

    /** The loop writes it, and the player reads it for its statistics. */
    @Volatile
    private var rtt = 100.milliseconds

    // State of the loop. Only the thread in run() touches it.
    private var deliverFrom = firstSequence
    private var highest = Srt.seqNext(firstSequence, -1)
    private val buffer = HashMap<Int, ByteArray?>()
    private val losses = LinkedHashMap<Int, Loss>()
    private var ackNumber = 0
    private val ackTimes = LinkedHashMap<Int, Duration>()
    private var lastAckedSequence = -1
    private var lastAck = Duration.ZERO
    private var lastSend = Duration.ZERO
    private var lastNakScan = Duration.ZERO
    private var lastReceive = Duration.ZERO
    private var rttVariance = 50.milliseconds
    private var rateWindowStart = Duration.ZERO
    private var rateWindowPackets = 0
    private var rateWindowBytes = 0L
    private var packetRate = 0
    private var byteRate = 0

    private class Loss(val detected: Duration, var lastNak: Duration)

    init {
        // A listener may wait long for its caller, so the clocks of the loop start at the connection.
        val now = started.elapsedNow()
        lastReceive = now
        lastSend = now
        lastAck = now
        rateWindowStart = now
    }

    fun stats(): SrtStats = SrtStats(
        received.load(), retransmitted.load(), lost.load(), recovered.load(), skipped.load(), undecryptable.load(), naks.load(),
    )

    /** The same counts as an app reads them (#1372). */
    fun transport(): TransportStats = TransportStats(
        receivedPackets = received.load(),
        retransmittedPackets = retransmitted.load(),
        lostPackets = lost.load(),
        recoveredPackets = recovered.load(),
        skippedPackets = skipped.load(),
        roundTrip = rtt,
        latency = latency,
    )

    /** Ends the connection. The loop sends a shutdown to the peer and closes the socket. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        connection.cancel()
    }

    /** The receive loop. It returns when the peer shuts down or [close] runs, and throws when the link fails. */
    fun run() {
        val packet = ByteArray(RECEIVE_BUFFER)
        var failure: Throwable? = null
        try {
            while (!closed.load()) {
                val got = connection.read(packet, 0, packet.size, TICK)
                if (got < 0) break
                val now = started.elapsedNow()
                if (got >= Srt.HEADER) {
                    lastReceive = now
                    if (!handle(packet, got, now)) break
                }
                timers(started.elapsedNow())
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (failure == null && closed.load()) { val _ = runCatching { send(Srt.SHUTDOWN, 0, 0, ByteArray(4)) } }
            closed.store(true)
            connection.close()
            output.close(failure)
        }
    }

    /** Handles one packet. Returns false when the peer ended the connection. */
    private fun handle(packet: ByteArray, length: Int, now: Duration): Boolean {
        // Every packet after the handshake names this socket. A handshake is the exception: a
        // caller that repeats its conclusion may still address socket 0 (#1039).
        val handshake = Srt.isControl(packet) && Srt.controlType(packet) == Srt.HANDSHAKE
        if (!handshake && Srt.destination(packet) != socketId) return true
        if (!Srt.isControl(packet)) {
            data(packet, length, now)
            return true
        }
        when (Srt.controlType(packet)) {
            Srt.SHUTDOWN -> return false
            Srt.PEERERROR -> throw MediaIoException("The SRT sender reported an error ${Srt.typeInfo(packet)}")
            Srt.ACKACK -> ackAck(Srt.typeInfo(packet), now)
            Srt.DROPREQ -> if (length >= Srt.HEADER + 8) dropRange(packet.word(Srt.HEADER) and Srt.SEQ_MASK, packet.word(Srt.HEADER + 4) and Srt.SEQ_MASK)
            Srt.HANDSHAKE -> {
                // A caller that missed our conclusion sends its own again. It gets the same answer.
                val handshake = Handshake.decode(packet, length)
                if (conclusionReply != null && handshake?.type == Srt.HS_CONCLUSION) {
                    send(Srt.HANDSHAKE, 0, 0, conclusionReply)
                }
            }
            Srt.EXTENDED -> if (Srt.controlSubtype(packet) == Srt.EXT_KMREQ) keyRefresh(packet.copyOfRange(Srt.HEADER, length))
            else -> Unit
        }
        return true
    }

    private fun data(packet: ByteArray, length: Int, now: Duration) {
        received.bump()
        if (Srt.retransmitted(packet)) retransmitted.bump()
        countRate(length, now)
        val sequence = Srt.sequence(packet)
        if (Srt.seqDiff(sequence, deliverFrom) < 0 || buffer.containsKey(sequence)) return

        // With keys, a clear packet is not from the sender that has the passphrase. It is dropped
        // before it takes a place in the sequence, so the real packet can still arrive (#1039).
        if (keys != null && Srt.keyFlags(packet) == 0) {
            undecryptable.bump()
            return
        }
        val payload = packet.copyOfRange(0, length)
        val readable = if (Srt.keyFlags(packet) == 0) true else keys?.decrypt(payload, length) ?: false
        if (!readable) undecryptable.bump()
        // Asked last, so a clear packet from another sender cannot move the window (#1039).
        if (Srt.seqDiff(sequence, deliverFrom) >= MAX_WINDOW) {
            // A packet that nobody could decrypt may name any number, so it moves nothing.
            if (!readable) return
            startAgainAt(sequence)
        }

        val past = Srt.seqDiff(sequence, highest)
        if (past > 0) {
            if (past > 1) {
                val missing = ArrayList<Int>(past - 1)
                var s = Srt.seqNext(highest)
                while (s != sequence) {
                    losses[s] = Loss(now, now)
                    missing += s
                    s = Srt.seqNext(s)
                }
                lost.bump(missing.size)
                sendNak(missing)
            }
            highest = sequence
        } else if (losses.remove(sequence) != null) {
            recovered.bump()
        }
        buffer[sequence] = if (readable) payload.copyOfRange(Srt.HEADER, length) else null
        deliver()
    }

    /**
     * After an outage of a fast stream, the first packet lies past the window. The packets that wait
     * are handed out in order, the gap counts as skipped, and the stream goes on at [sequence] (#1485).
     */
    private fun startAgainAt(sequence: Int) {
        val gap = Srt.seqDiff(sequence, deliverFrom)
        var given = 0
        for (waiting in buffer.keys.sortedBy { Srt.seqDiff(it, deliverFrom) }) {
            val payload = buffer[waiting]
            if (payload != null && payload.isNotEmpty()) output.trySend(payload)
            given++
        }
        buffer.clear()
        losses.clear()
        val unseen = Srt.seqDiff(sequence, highest) - 1
        if (unseen > 0) lost.bump(unseen)
        skipped.bump(gap - given)
        deliverFrom = sequence
        highest = Srt.seqNext(sequence, -1)
    }

    /** Hands every packet that is next in order to [output]. */
    private fun deliver() {
        while (buffer.containsKey(deliverFrom)) {
            val payload = buffer.remove(deliverFrom)
            if (payload != null && payload.isNotEmpty()) output.trySend(payload)
            deliverFrom = Srt.seqNext(deliverFrom)
        }
    }

    private fun timers(now: Duration) {
        giveUpLatePackets(now)
        // Once a tick, because after a long gap there are thousands of losses to go through (#1485).
        if (now - lastNakScan >= TICK) {
            lastNakScan = now
            repeatNaks(now)
        }
        if (now - lastAck >= ACK_INTERVAL && deliverFrom != lastAckedSequence) sendAck(now)
        if (now - lastSend >= KEEPALIVE_INTERVAL) send(Srt.KEEPALIVE, 0, 0, ByteArray(4))
        if (now - lastReceive >= PEER_IDLE_TIMEOUT) {
            throw MediaIoException("The SRT sender sent nothing for ${PEER_IDLE_TIMEOUT.inWholeSeconds} seconds")
        }
    }

    /** Skips the lost packets at the head of the line that waited longer than the latency. */
    private fun giveUpLatePackets(now: Duration) {
        var moved = false
        while (!buffer.containsKey(deliverFrom) && Srt.seqDiff(deliverFrom, highest) <= 0) {
            val loss = losses[deliverFrom]
            if (loss != null && now - loss.detected <= latency) break
            losses.remove(deliverFrom)
            skipped.bump()
            deliverFrom = Srt.seqNext(deliverFrom)
            moved = true
        }
        if (moved) deliver()
    }

    /** Asks again for each loss whose last NAK had time to come back. */
    private fun repeatNaks(now: Duration) {
        if (losses.isEmpty()) return
        val interval = maxOf(MIN_NAK_INTERVAL, rtt + rttVariance * 4)
        val due = ArrayList<Int>()
        for ((sequence, loss) in losses) {
            if (now - loss.lastNak >= interval) {
                loss.lastNak = now
                due += sequence
            }
        }
        if (due.isNotEmpty()) sendNak(due)
    }

    /** The sender gave up on [first] to [last]. Packets before the line are already gone. */
    private fun dropRange(first: Int, last: Int) {
        var s = if (Srt.seqDiff(first, deliverFrom) < 0) deliverFrom else first
        val span = Srt.seqDiff(last, s)
        if (span < 0 || span > MAX_WINDOW) return
        while (true) {
            losses.remove(s)
            if (Srt.seqDiff(s, deliverFrom) == 0 && !buffer.containsKey(s)) {
                skipped.bump()
                deliverFrom = Srt.seqNext(deliverFrom)
                if (Srt.seqDiff(deliverFrom, highest) > 0) highest = Srt.seqNext(deliverFrom, -1)
            }
            if (s == last) break
            s = Srt.seqNext(s)
        }
        deliver()
    }

    private fun keyRefresh(body: ByteArray) {
        val material = KeyMaterial.decode(body)
        val accepted = material != null && passphrase != null && keys != null && keys.load(material, passphrase)
        if (accepted) {
            send(Srt.EXTENDED, Srt.EXT_KMRSP, 0, body)
        } else {
            send(Srt.EXTENDED, Srt.EXT_KMRSP, 0, ByteArray(4).also { it.putWord(0, KM_STATE_BADSECRET) })
        }
    }

    private fun sendNak(lostSequences: List<Int>) {
        naks.bump()
        send(Srt.NAK, 0, 0, Srt.lossReport(lostSequences))
    }

    private fun sendAck(now: Duration) {
        ackNumber = (ackNumber + 1) and Srt.SEQ_MASK
        val body = ByteArray(28)
        body.putWord(0, deliverFrom)
        body.putWord(4, rtt.inWholeMicroseconds.toInt())
        body.putWord(8, rttVariance.inWholeMicroseconds.toInt())
        body.putWord(12, maxOf(2, Srt.FLOW_WINDOW - buffer.size))
        body.putWord(16, packetRate)
        body.putWord(20, maxOf(packetRate, 1))
        body.putWord(24, byteRate)
        send(Srt.ACK, 0, ackNumber, body)
        ackTimes[ackNumber] = now
        if (ackTimes.size > MAX_ACK_RECORDS) ackTimes.remove(ackTimes.keys.first())
        lastAck = now
        lastAckedSequence = deliverFrom
    }

    /** One round trip from an ACK to its ACKACK, smoothed the way libsrt smooths it. */
    private fun ackAck(number: Int, now: Duration) {
        val sent = ackTimes.remove(number) ?: return
        val sample = now - sent
        rttVariance = (rttVariance * 3 + (rtt - sample).absoluteValue) / 4
        rtt = (rtt * 7 + sample) / 8
    }

    private fun countRate(length: Int, now: Duration) {
        rateWindowPackets++
        rateWindowBytes += length
        val span = now - rateWindowStart
        if (span >= 1.seconds) {
            packetRate = (rateWindowPackets / span.toDouble(kotlin.time.DurationUnit.SECONDS)).toInt()
            byteRate = (rateWindowBytes / span.toDouble(kotlin.time.DurationUnit.SECONDS)).toInt()
            rateWindowStart = now
            rateWindowPackets = 0
            rateWindowBytes = 0
        }
    }

    private fun send(type: Int, subtype: Int, info: Int, body: ByteArray) {
        val packet = Srt.control(type, subtype, info, timestamp(started), peerSocketId, body)
        try {
            connection.write(packet, 0, packet.size)
        } catch (failure: MediaIoException) {
            // A packet that the system could not send is a lost packet, as when the device changes its
            // network. The next one follows by itself, and only the sender's silence ends the stream (#1479).
            if (closed.load()) throw failure
            return
        }
        lastSend = started.elapsedNow()
    }

    companion object {
        private val TICK = 5.milliseconds
        private val ACK_INTERVAL = 10.milliseconds
        private val MIN_NAK_INTERVAL = 20.milliseconds
        private val KEEPALIVE_INTERVAL = 1.seconds
        private val PEER_IDLE_TIMEOUT = 5.seconds
        private val HANDSHAKE_RETRY = 250.milliseconds
        private const val RECEIVE_BUFFER = 2048
        private const val SOCKET_BUFFER = 4 shl 20
        private const val MAX_WINDOW = Srt.FLOW_WINDOW * 2
        private const val MAX_ACK_RECORDS = 1024
        private const val KM_STATE_NOSECRET = 3
        private const val KM_STATE_BADSECRET = 4

        /** About 5 MB of 1316-byte payloads, or several seconds of a busy stream. The oldest go first. */
        const val QUEUE_PACKETS = 4096

        private fun timestamp(started: TimeMark): Int = started.elapsedNow().inWholeMicroseconds.toInt()

        private fun newSocketId(random: (Int) -> ByteArray): Int = (random(4).word(0) and 0x3FFFFFFF).coerceAtLeast(1)

        /**
         * Dials the sender at [address] and runs the handshake: an induction to get the cookie,
         * then a conclusion that carries the options and, with a passphrase, the stream key.
         * [active] answers false once the caller gave up waiting. A test gives [dial] a recorded sender,
         * and [random] the numbers of the recording.
         */
        fun call(
            address: SrtAddress,
            random: (Int) -> ByteArray = ::secureRandomBytes,
            dial: (host: String, port: Int) -> Connection = { host, port -> openUdp(host, port, SOCKET_BUFFER) },
            active: () -> Boolean,
        ): SrtReceiver {
            val started = TimeSource.Monotonic.markNow()
            val deadline = started + address.connectTimeout
            val where = "${address.host} port ${address.port}"
            val socketId = newSocketId(random)
            val isn = random(4).word(0) and Srt.SEQ_MASK
            val induction = Handshake(4, 0, 2, isn, Srt.HS_INDUCTION, socketId, 0).encode()
            // Each address of the host gets an equal part of the time that is left, because a UDP
            // socket cannot say whether anybody is at an address (#1475).
            val hosts = hostAddresses(address.host)
            var found: Pair<Connection, Handshake>? = null
            var refused: MediaIoException? = null
            for ((index, host) in hosts.withIndex()) {
                val share = -deadline.elapsedNow() / (hosts.size - index)
                val candidate = dial(host, address.port)
                try {
                    found = candidate to exchange(candidate, induction, started, TimeSource.Monotonic.markNow() + share, active, where) { it.type == Srt.HS_INDUCTION }
                    break
                } catch (failure: Throwable) {
                    candidate.close()
                    if (failure !is MediaIoException || !active()) throw failure
                    refused = failure
                }
            }
            val (connection, inducted) = found ?: throw refused ?: MediaIoException("No SRT sender answered at $where")
            try {
                if (inducted.version < 5 || inducted.extension != Srt.MAGIC) {
                    throw MediaIoException("The sender at $where does not speak SRT handshake version 5")
                }

                val latencyMs = address.latency.inWholeMilliseconds.toInt()
                val created = address.passphrase?.let { KeyMaterial.create(it, address.keyLength, random) }
                val extensions = buildList {
                    add(Srt.EXT_HSREQ to Handshake.srtOptions(latencyMs, latencyMs))
                    if (created != null) add(Srt.EXT_KM_REQUEST to created.first.encode())
                    address.streamId?.let { add(Srt.EXT_SID to Handshake.streamIdExtension(it)) }
                }
                val flags = Srt.FLAG_HS or (if (created != null) Srt.FLAG_KM else 0) or (if (address.streamId != null) Srt.FLAG_CONFIG else 0)
                val conclusion = Handshake(
                    5, if (created != null) address.keyLength / 8 else 0, flags, isn, Srt.HS_CONCLUSION, socketId, inducted.cookie, extensions,
                ).encode()
                val concluded = exchange(connection, conclusion, started, deadline, active, where) {
                    it.type == Srt.HS_CONCLUSION || it.type >= Srt.HS_REJECT_BASE
                }
                if (concluded.type >= Srt.HS_REJECT_BASE) throw MediaIoException(rejection(concluded.type, where))

                val keys = created?.let { (material, key) ->
                    val response = concluded.extension(Srt.EXT_KM_RESPONSE)
                    if (response == null || response.size <= 4) {
                        val state = response?.takeIf { it.size == 4 }?.word(0)
                        throw MediaIoException(
                            if (state == KM_STATE_NOSECRET) "The SRT sender at $where has no passphrase" else "The SRT sender at $where has another passphrase",
                        )
                    }
                    PayloadKeys().also { it.setEven(key, material.salt) }
                }
                val peerSend = concluded.extension(Srt.EXT_HSRSP)?.takeIf { it.size >= 12 }?.word(8)?.and(0xFFFF) ?: 0
                return SrtReceiver(
                    connection, socketId, concluded.socketId, isn, keys, address.passphrase,
                    maxOf(address.latency, peerSend.milliseconds), started, conclusionReply = null,
                )
            } catch (failure: Throwable) {
                connection.close()
                throw failure
            }
        }

        /**
         * Waits on the port of [address] for a caller, answers its induction with a cookie and its
         * conclusion with our options, and takes its stream key with the passphrase. A test gives [bind]
         * a recorded caller, and [random] the numbers of the recording.
         */
        fun listen(
            address: SrtAddress,
            random: (Int) -> ByteArray = ::secureRandomBytes,
            bind: (host: String?, port: Int) -> Connection = { host, port -> listenUdp(port, SOCKET_BUFFER, host) },
            active: () -> Boolean,
        ): SrtReceiver {
            val connection = bind(address.host.ifEmpty { null }, address.port)
            try {
                val started = TimeSource.Monotonic.markNow()
                val socketId = newSocketId(random)
                val cookie = random(4).word(0)
                val packet = ByteArray(RECEIVE_BUFFER)
                // A listener waits for its first caller as long as the reader wants. Once a caller
                // starts a handshake, it has the connect timeout to finish it (#1036).
                var handshakeStarted: TimeMark? = null
                var lastHandshake = "none"
                while (true) {
                    if (!active()) throw MediaIoException("The SRT listener stopped waiting")
                    val begun = handshakeStarted
                    if (begun != null && begun.elapsedNow() > address.connectTimeout) {
                        throw MediaIoException(
                            "An SRT caller started a handshake on port ${address.port} and did not finish it within " +
                                "${address.connectTimeout}; the last handshake it sent was $lastHandshake",
                        )
                    }
                    val got = connection.read(packet, 0, packet.size, HANDSHAKE_RETRY)
                    if (got < 0) throw MediaIoException("The SRT listener socket closed")
                    if (got < Srt.HEADER || !Srt.isControl(packet) || Srt.controlType(packet) != Srt.HANDSHAKE) continue
                    val handshake = Handshake.decode(packet, got) ?: continue
                    lastHandshake = "type ${handshake.type}, version ${handshake.version}"
                    when (handshake.type) {
                        Srt.HS_INDUCTION -> {
                            if (handshakeStarted == null) handshakeStarted = TimeSource.Monotonic.markNow()
                            val reply = Handshake(5, 0, Srt.MAGIC, handshake.initialSequence, Srt.HS_INDUCTION, socketId, cookie).encode()
                            sendHandshake(connection, reply, started, handshake.socketId)
                        }
                        Srt.HS_CONCLUSION -> {
                            if (handshake.cookie != cookie) {
                                lastHandshake += ", with a cookie this listener did not give"
                                continue
                            }
                            // The caller proved it got our cookie, so it is the peer from now on (#1040).
                            connection.confirmPeer()
                            return conclude(connection, address, handshake, socketId, started)
                        }
                    }
                }
            } catch (failure: Throwable) {
                connection.close()
                throw failure
            }
        }

        private fun conclude(connection: Connection, address: SrtAddress, request: Handshake, socketId: Int, started: TimeMark): SrtReceiver {
            val peer = request.socketId
            val options = request.extension(Srt.EXT_HSREQ)?.takeIf { it.size >= 12 }
            val peerReceiveMs = options?.word(8)?.ushr(16) ?: 0
            val peerSendMs = options?.word(8)?.and(0xFFFF) ?: 0
            val kmRequest = request.extension(Srt.EXT_KM_REQUEST)
            val passphrase = address.passphrase
            fun reject(reason: Int, message: String): Nothing {
                val refusal = Handshake(5, 0, 0, request.initialSequence, reason, socketId, 0).encode()
                val _ = runCatching { sendHandshake(connection, refusal, started, peer) }
                throw MediaIoException(message)
            }
            val keys = when {
                passphrase == null && kmRequest == null -> null
                passphrase == null -> reject(Srt.REJECT_UNSECURE, "The SRT caller encrypts, and this address has no passphrase")
                kmRequest == null -> reject(Srt.REJECT_UNSECURE, "The SRT caller does not encrypt, and this address has a passphrase")
                else -> {
                    val material = KeyMaterial.decode(kmRequest) ?: reject(Srt.REJECT_UNKNOWN, "The SRT caller sent key material this receiver cannot read")
                    PayloadKeys().takeIf { it.load(material, passphrase) }
                        ?: reject(Srt.REJECT_BADSECRET, "The SRT caller has another passphrase")
                }
            }
            val latency = maxOf(address.latency, peerSendMs.milliseconds)
            val extensions = buildList {
                add(Srt.EXT_HSRSP to Handshake.srtOptions(latency.inWholeMilliseconds.toInt(), peerReceiveMs))
                if (keys != null) add(Srt.EXT_KM_RESPONSE to kmRequest!!)
            }
            val flags = Srt.FLAG_HS or (if (keys != null) Srt.FLAG_KM else 0)
            val reply = Handshake(5, 0, flags, request.initialSequence, Srt.HS_CONCLUSION, socketId, 0, extensions).encode()
            sendHandshake(connection, reply, started, peer)
            return SrtReceiver(connection, socketId, peer, request.initialSequence and Srt.SEQ_MASK, keys, passphrase, latency, started, reply)
        }

        private fun sendHandshake(connection: Connection, body: ByteArray, started: TimeMark, destination: Int) {
            val packet = Srt.control(Srt.HANDSHAKE, 0, 0, timestamp(started), destination, body)
            connection.write(packet, 0, packet.size)
        }

        /** Sends [body] every 250 ms until a handshake that [accept] takes comes back, or [deadline] passes. */
        private fun exchange(
            connection: Connection,
            body: ByteArray,
            started: TimeMark,
            deadline: TimeMark,
            active: () -> Boolean,
            where: String,
            accept: (Handshake) -> Boolean,
        ): Handshake {
            val packet = ByteArray(RECEIVE_BUFFER)
            while (true) {
                if (!active()) throw MediaIoException("The SRT call to $where stopped")
                if (deadline.hasPassedNow()) throw MediaIoException("No SRT sender answered at $where")
                sendHandshake(connection, body, started, 0)
                val until = TimeSource.Monotonic.markNow() + HANDSHAKE_RETRY
                while (!until.hasPassedNow()) {
                    val got = connection.read(packet, 0, packet.size, -until.elapsedNow())
                    if (got < 0) throw MediaIoException("The SRT socket closed")
                    if (got < Srt.HEADER || !Srt.isControl(packet) || Srt.controlType(packet) != Srt.HANDSHAKE) continue
                    val handshake = Handshake.decode(packet, got) ?: continue
                    if (accept(handshake)) return handshake
                }
            }
        }

        private fun rejection(type: Int, where: String): String = when (type) {
            Srt.REJECT_BADSECRET -> "The SRT sender at $where has another passphrase"
            Srt.REJECT_UNSECURE -> "The SRT sender at $where and this address do not agree on encryption: one has a passphrase and the other has none"
            else -> "The SRT sender at $where refused the connection, reason ${type - Srt.HS_REJECT_BASE}"
        }
    }
}

private fun AtomicLong.bump(by: Int = 1) {
    val _ = addAndFetch(by.toLong())
}
