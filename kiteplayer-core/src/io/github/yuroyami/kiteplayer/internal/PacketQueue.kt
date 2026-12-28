package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/**
 * Compressed packets for one stream, on their way from the demux worker to a decoder.
 *
 * Single producer, single consumer. The demux worker writes and one decoder worker reads, which is
 * what lets the wake-up mechanism be two conflated channels instead of a condition variable.
 *
 * Every packet carries the [Generation] it was read under. On a seek the core bumps the generation
 * and flushes, and anything that slips through afterwards is filtered by comparison at the next hop.
 * That single integer replaces a flush handshake across four workers.
 *
 * Accounting is kept in three dimensions because each answers a different question. Packet count and
 * byte total bound memory. Media duration bounds latency, and it is the only one of the three that
 * means the same thing for a 4K video stream and for a low bitrate audio stream. ffplay's network
 * latency servo measures buffer health in packet counts, and that is exactly why it behaves
 * differently on every stream.
 */
internal class PacketQueue(
    val streamIndex: Int,
    /** Marks the stream well buffered. Does not stall the producer. */
    private val softLimitUs: Long,
) {
    private val lock = SynchronizedObject()
    private val items = ArrayDeque<Entry>()

    private var bytes = 0L
    private var durationUs = 0L
    private var generation = Generation.Initial
    private var closed = false
    private var endOfStream = false
    private var overForNow = false
    private var newestEnd: Long? = null

    /** True when [dropFromTail] cut the packets that the next one follows. */
    private var cutAtTail = false

    /** Conflated, so a signal sent before the consumer waits is kept rather than lost. */
    private val notEmpty = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val drained = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private class Entry(
        val packet: PlayerPacket,
        val generation: Generation,
        val bytes: Int,
        val durationUs: Long,
        val startUs: Long?,
        val endUs: Long?,
        /** True when the packets right before this one are gone. */
        val afterCut: Boolean,
    )

    val count: Int get() = synchronized(lock) { items.size }
    val bytesBuffered: Long get() = synchronized(lock) { bytes }
    val bufferedUs: Long get() = synchronized(lock) { durationUs }
    val isEndOfStream: Boolean get() = synchronized(lock) { endOfStream }

    /** The epoch whose packets the queue takes. */
    val epoch: Generation get() = synchronized(lock) { generation }

    /** True when the stream ended only because it has given nothing for a long time (#570). */
    val isOverForNow: Boolean get() = synchronized(lock) { endOfStream && overForNow }

    /** True when this stream holds enough to start, or has nothing more to give. */
    fun isReady(readyUs: Long, readyPackets: Int): Boolean = synchronized(lock) {
        endOfStream || durationUs >= readyUs || items.size >= readyPackets
    }

    /** True when the stream is buffered past its soft target. Only informs the buffering state. */
    val isWellBuffered: Boolean get() = synchronized(lock) { endOfStream || durationUs >= softLimitUs }

    /** True when the stream has ended for now, so no more packets come behind those still here. */
    val hasEnded: Boolean get() = synchronized(lock) { endOfStream }

    /**
     * Adds a packet. Never suspends and never rejects.
     *
     * Backpressure is deliberately not here. A per-stream limit that stalls the producer deadlocks
     * on badly interleaved files: the video queue fills, the demuxer stops, the audio decoder
     * starves, the audio clock stops, and the video is never consumed. The stall decision belongs to
     * the core, which can see every stream at once.
     */
    fun offer(packet: PlayerPacket, generation: Generation) {
        val accepted = synchronized(lock) {
            if (closed || generation != this.generation) {
                false
            } else {
                val knownDurationUs = packet.duration?.micros
                val durationUs = knownDurationUs ?: 0L
                val startUs = packet.pts?.micros ?: packet.dts?.micros
                items.addLast(
                    Entry(
                        packet = packet,
                        generation = generation,
                        bytes = packet.sizeBytes,
                        durationUs = durationUs,
                        startUs = startUs,
                        endUs = startUs?.let { start -> knownDurationUs?.let { start + it } },
                        afterCut = cutAtTail,
                    ),
                )
                cutAtTail = false
                bytes += packet.sizeBytes
                this.durationUs += durationUs
                val end = startUs?.let { it + durationUs }
                val newest = newestEnd
                if (end != null && (newest == null || end > newest)) newestEnd = end
                true
            }
        }
        if (accepted) notEmpty.trySend(Unit) else packet.close()
    }

    /**
     * Marks the end of the stream.
     *
     * The consumer sees this as a null packet from [receive], which is exactly the in-band drain
     * signal libavcodec expects. An in-band signal cannot overtake real data and needs no side
     * channel.
     *
     * @param forNow true for a stream that only gives nothing for a long time, and may come back (#570).
     */
    fun signalEndOfStream(generation: Generation, forNow: Boolean = false) {
        synchronized(lock) {
            if (generation != this.generation) return
            endOfStream = true
            overForNow = forNow
        }
        notEmpty.trySend(Unit)
    }

    /**
     * Takes back an end that [signalEndOfStream] marked, for a stream that was over only for now
     * and gives packets again (#570).
     */
    fun reopen(generation: Generation) {
        synchronized(lock) {
            if (generation == this.generation) endOfStream = false
        }
    }

    /**
     * Takes the next packet of the current generation without suspending.
     *
     * The non-suspending form is what a worker that must stay interruptible uses. Wrapping the suspending
     * [receive] in a timeout is not the same thing: a receive that has already taken a packet can still be
     * cancelled before it delivers it, and that packet is then owned by nobody and never closed.
     *
     * @return the packet, or null when nothing of the current generation is queued, whether because the
     *         queue is empty, has ended, or was closed. Packets from a superseded generation are closed and
     *         skipped rather than returned.
     */
    fun poll(): PlayerPacket? {
        val taken = synchronized(lock) {
            var found: PlayerPacket? = null
            while (items.isNotEmpty()) {
                val entry = items.removeFirst()
                bytes -= entry.bytes
                durationUs -= entry.durationUs
                if (entry.generation != generation) {
                    entry.packet.close()
                    continue
                }
                found = entry.packet
                break
            }
            found
        }
        if (taken != null) drained.trySend(Unit)
        return taken
    }

    /**
     * Fires when there may be something to [poll], and when the queue ends or closes.
     *
     * The wake-up is advisory: the signal is conflated and a cancellation can consume one, so a caller
     * bounds this wait and polls again afterwards. No packet can be lost that way, because nothing is taken
     * out of the queue here.
     */
    val dataSignal: ReceiveChannel<Unit> get() = notEmpty

    /** True when there is no reason to wait on [dataSignal]: a packet, the end of the stream or a close. */
    val hasNews: Boolean get() = synchronized(lock) { items.isNotEmpty() || closed || endOfStream }

    /**
     * Takes the next packet of the current generation, suspending until there is one.
     *
     * @return the packet, or null when the stream has ended or the queue was closed. Packets from a
     *         superseded generation are closed and skipped without being returned.
     */
    suspend fun receive(): PlayerPacket? {
        while (true) {
            poll()?.let { return it }
            val done = synchronized(lock) { closed || endOfStream }
            if (done) return null
            notEmpty.receive()
        }
    }

    /** Fires when the queue has been read from, and when it closes. */
    val drainSignal: ReceiveChannel<Unit> get() = drained

    /**
     * Discards everything and moves to [generation].
     *
     * Called during a seek, after the demux worker has acknowledged that it stopped reading and
     * before any decoder is flushed. That order is what stops a packet of the old generation from
     * reaching a freshly flushed decoder.
     */
    fun flushTo(generation: Generation) {
        val toClose = synchronized(lock) {
            val pending = items.toList()
            items.clear()
            bytes = 0
            durationUs = 0
            endOfStream = false
            newestEnd = null
            cutAtTail = false
            this.generation = generation
            pending
        }
        toClose.forEach { it.packet.close() }
        // Wake both ends: a consumer waiting for a packet must re-check, and a producer waiting for
        // room must learn there is room.
        notEmpty.trySend(Unit)
        drained.trySend(Unit)
    }

    /**
     * Drops packets from the newest end.
     *
     * Used only for the pathological interleaving case, where one
     * stream must be truncated so another can keep playing. A gap in one stream beats a frozen
     * player.
     *
     * Legal only at the tail of a run that has not been decoded yet. Compressed frames reference each
     * other, so dropping an arbitrary packet from the middle of a group of pictures leaves every later
     * frame in that group undecodable, and the picture breaks up instead of skipping. A discard that
     * is safe anywhere has to cut whole groups of pictures, which needs a cache that knows where they
     * begin; that cache does not exist yet, so nothing may call this outside the case above.
     *
     * @return how many packets were dropped.
     */
    fun dropFromTail(targetBytes: Long): Int {
        val toClose = mutableListOf<PlayerPacket>()
        synchronized(lock) {
            while (bytes > targetBytes && items.isNotEmpty()) {
                val entry = items.removeLast()
                bytes -= entry.bytes
                durationUs -= entry.durationUs
                toClose += entry.packet
            }
            if (toClose.isNotEmpty()) cutAtTail = true
        }
        toClose.forEach { it.close() }
        return toClose.size
    }

    /** The time of the first packet read after [cutoffUs], by its decode time where it has one, or null (#1696). */
    fun firstAfter(cutoffUs: Long): Long? = synchronized(lock) {
        items.firstNotNullOfOrNull { entry -> entry.packet.readUs?.takeIf { it > cutoffUs } }
    }

    /**
     * Drops every packet from the first one at or after [fromUs] on, for a source that reads them again from there (#1696).
     * The next packet offered is that one, so there is no gap. An end that was marked goes too.
     *
     * @return how many bytes were dropped and the time of the first packet that went, or null when none was there.
     */
    fun cutFrom(fromUs: Long): Cut? {
        val toClose = mutableListOf<PlayerPacket>()
        val dropped = synchronized(lock) {
            val at = items.indexOfFirst { entry -> entry.packet.readUs?.let { it >= fromUs } == true }
            if (at < 0) return null
            val atUs = items[at].packet.readUs ?: fromUs
            val before = bytes
            while (items.size > at) {
                val entry = items.removeLast()
                bytes -= entry.bytes
                durationUs -= entry.durationUs
                toClose += entry.packet
            }
            endOfStream = false
            newestEnd = items.mapNotNull { it.endUs ?: it.startUs }.maxOrNull() ?: atUs
            Cut(before - bytes, atUs)
        }
        toClose.forEach { it.close() }
        return dropped
    }

    /** What [cutFrom] did. */
    class Cut(val bytes: Long, val atUs: Long)

    /**
     * When the packet is decoded, for a packet that the reads can come back to. Pictures without decode times stand in
     * another order than their times, so only their keyframes count.
     */
    private val PlayerPacket.readUs: Long? get() = dts?.micros ?: pts?.micros?.takeIf { isKeyframe }

    /**
     * Drops timestamped packets that finish at or before [cutoffUs] from the oldest end.
     *
     * This is for inactive audio/subtitle switch caches only. A decoder consuming the queue must
     * never race it, and video must never use it: compressed video frames can reference packets
     * before the cutoff. A packet with no timestamp at all stops the trim so a fully opaque packet
     * is never guessed away, unless the caller says what bounds it. The caller owns the single-consumer guarantee by parking or selecting
     * another lane.
     *
     * @param assumedDurationUs stands in for a missing duration: a packet with a start but no
     *        duration is treated as ending at start plus this. FFmpeg leaves `AVPacket.duration`
     *        at zero routinely, and without a stand-in one such packet would stop this trim
     *        forever and let its lane grow until it owned the whole byte budget. Each caller
     *        states a bound generous for its lane kind rather than sharing one guess.
     * @param untimedEndsByNext lets a packet with no timestamp at all go once the next packet that
     *        has one starts at or before [cutoffUs], because it plays before that one. True only for
     *        sound, whose packets play one after another: FFmpeg dates a late AAC sound only at the
     *        start of each PES packet, so its cache would otherwise never trim (#509). A subtitle
     *        before a later cue can still be showing, so subtitles keep the stop.
     */
    fun dropBefore(cutoffUs: Long, assumedDurationUs: Long, untimedEndsByNext: Boolean = false): Int {
        val toClose = mutableListOf<PlayerPacket>()
        synchronized(lock) {
            while (items.isNotEmpty()) {
                val entry = items.first()
                val endUs = entry.endUs
                    ?: entry.startUs?.let { start -> start + assumedDurationUs }
                    ?: items.takeIf { untimedEndsByNext }?.firstNotNullOfOrNull { it.startUs }
                    ?: break
                if (endUs > cutoffUs) break
                items.removeFirst()
                bytes -= entry.bytes
                durationUs -= entry.durationUs
                toClose += entry.packet
            }
        }
        if (toClose.isNotEmpty()) drained.trySend(Unit)
        toClose.forEach { it.close() }
        return toClose.size
    }

    /**
     * Drops what a decoder starting from this cache could not use, for an inactive picture cache
     * that no decoder reads (#527): every packet before the newest keyframe that starts at or before
     * [cutoffUs], or, when none does, every packet before the first keyframe, which nothing can
     * decode. What stays always starts on a keyframe, at or before the position when the cache
     * reaches back that far, so a switch to it shows the picture at the position.
     *
     * @param elseNothing true for the picture that plays, whose decoder has the packets before the first one here:
     *        without a keyframe at or before [cutoffUs] everything stays (#1859).
     * @return how many packets were dropped.
     */
    fun dropBeforeKeyframe(cutoffUs: Long, elseNothing: Boolean = false): Int {
        val toClose = mutableListOf<PlayerPacket>()
        synchronized(lock) {
            val keepFrom = items.indexOfLast { entry ->
                val start = entry.startUs
                entry.packet.isKeyframe && start != null && start <= cutoffUs
            }.takeIf { it >= 0 }
                ?: 0.takeIf { elseNothing }
                ?: items.indexOfFirst { it.packet.isKeyframe }.takeIf { it >= 0 }
                ?: items.size
            repeat(keepFrom) {
                val entry = items.removeFirst()
                bytes -= entry.bytes
                durationUs -= entry.durationUs
                toClose += entry.packet
            }
        }
        if (toClose.isNotEmpty()) drained.trySend(Unit)
        toClose.forEach { it.close() }
        return toClose.size
    }

    /** True when a packet that one here is built on was cut, so a decoder cannot run through them all (#1859). */
    val hasHole: Boolean
        get() = synchronized(lock) {
            cutAtTail || items.withIndex().any { (at, entry) -> entry.afterCut && !(at == 0 && entry.packet.isKeyframe) }
        }

    /** True when a keyframe is among the retained packets, so a decoder can start from them (#527). */
    val holdsKeyframe: Boolean get() = synchronized(lock) { items.any { it.packet.isKeyframe } }

    /**
     * The oldest timestamp still retained, for validating a current-position switch cache. A packet
     * with none is skipped: it plays before the next one that has one, so that one is the earliest
     * time the cache provably holds (#509).
     */
    val firstTimestampUs: Long?
        get() = synchronized(lock) { items.firstNotNullOfOrNull { it.startUs } }

    /** The time of the packet that leaves next, or null when it has none or the queue is empty. */
    val firstStartUs: Long? get() = synchronized(lock) { items.firstOrNull()?.startUs }

    /**
     * The latest end of any packet this queue was given since its last flush, whether or not a
     * decoder has taken it since, or null when it was given none. A stream whose newest end lies
     * behind the position has run out (#509).
     */
    val newestEndUs: Long? get() = synchronized(lock) { newestEnd }

    /**
     * How far the retained packets provably reach, for validating a current-position switch cache:
     * the end of the newest packet that has a timestamp, or its start when it carries no duration.
     * FFmpeg dates the AAC sound of a transport stream it found after the open only at the start of
     * each PES packet, which holds several frames, and gives no frame a duration, because only a
     * decoder learns AAC's rate. Reading coverage from the newest packet alone refused every switch
     * to such a sound (#509).
     */
    val lastTimestampUs: Long?
        get() = synchronized(lock) { items.asReversed().firstNotNullOfOrNull { it.endUs ?: it.startUs } }

    fun close() {
        val toClose = synchronized(lock) {
            if (closed) return
            closed = true
            val pending = items.toList()
            items.clear()
            bytes = 0
            durationUs = 0
            pending
        }
        toClose.forEach { it.packet.close() }
        notEmpty.trySend(Unit)
        drained.trySend(Unit)
    }
}
