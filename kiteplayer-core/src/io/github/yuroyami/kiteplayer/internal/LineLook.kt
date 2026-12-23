@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.NO_POSITION
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.closeOpenCues

/** What a [LineLook] found for one subtitle track: its cues, and the ASS events for a typesetter. */
internal class FoundLines(val stream: PlayerStreamInfo, val cues: List<SubtitleCue>, val events: List<TypesetOp.Event>)

/**
 * The one look back for the subtitle line that runs where a seek landed (#1387).
 *
 * A Matroska file stores a line once, at its start, and the reads after a seek go on from a keyframe,
 * so a line that began before that keyframe is not read. The demux lane reads a little of the file
 * before the keyframe for it, and then goes back to where the reads were. It does this
 *
 * - after the picture and the sound of the seek are there, so neither waits for it,
 * - only while the read-ahead holds twice the time that the look needs on this link, and it gives
 *   up when half of the read-ahead is gone,
 * - at most once for each seek, and not when the lines around the new place were read before,
 * - from [REACH_US] before the keyframe, or less when that is more than half of [MOST_BYTES], and
 *   never more than [MOST_BYTES].
 *
 * So it costs a source two seeks, up to [MOST_BYTES], and the packets since the last keyframe, which
 * are read again on the way back. A line that began earlier than that stays away.
 *
 * Every member belongs to the demux lane.
 */
internal class LineLook(private val session: OpenSession, private val host: WorkerHost) {
    /** The first time read since the reads last moved: the keyframe that a seek landed on. */
    private var landedUs = NO_POSITION
    private var newestUs = NO_POSITION
    private var bytesRead = 0L

    /** What was looked for before [OpenSession.linesReadFromUs], and for which tracks. */
    private var lookedFromUs = NO_POSITION
    private var lookedFor: Set<Int> = emptySet()

    /** The picture when there is one, as in [ReadRate]. */
    private val measured: Int? get() = session.videoStream?.index ?: session.audioStream?.index

    /** The lane was restarted, so the reads may stand elsewhere. */
    fun restarted() {
        landedUs = NO_POSITION
        newestUs = NO_POSITION
        bytesRead = 0L
    }

    /** A packet of the reads that play, after it was not dropped as one read before. */
    fun packetRead(index: Int, atUs: Long?, bytes: Int) {
        if (!session.source.subtitlesStoredOnce) return
        bytesRead += bytes
        if (index != measured || atUs == null) return
        if (landedUs == NO_POSITION) {
            landedUs = atUs
            // Reads that land inside what was read before make it longer. Any others start anew.
            val from = session.linesReadFromUs
            if (from == NO_POSITION || atUs < from || atUs > session.linesReadToUs + CONTIGUOUS_US) {
                session.linesReadFromUs = atUs
                session.linesReadToUs = atUs
                session.linesDroppedToUs = NO_POSITION
                lookedFor = emptySet()
            }
        }
        newestUs = maxOf(newestUs, atUs)
        session.linesReadToUs = maxOf(session.linesReadToUs, atUs)
    }

    /** Whether to look now. [idle] says that the lane has nothing else to do, with the read-ahead full. */
    fun isDue(idle: Boolean): Boolean {
        if (!session.linesWanted.value || landedUs == NO_POSITION || session.preloading.value) return false
        val tracks = tracks()
        // A track chosen a moment later is looked for then.
        if (tracks.isEmpty()) return false
        val source = session.source
        val isOver = host.positionUs > landedUs + REACH_US
        if (!source.subtitlesStoredOnce || !source.seekable || isOver || fromUs() >= landedUs || knows(tracks)) {
            session.linesWanted.value = false
            return false
        }
        val queues = session.selectedQueues()
        if (queues.isEmpty()) return false
        if (idle) return true
        val readyUs = host.readyUs(session)
        if (queues.any { !it.isReady(readyUs, host.readyPackets(session)) }) return false
        val rate = session.readRate.mediaPerReadSecond(RATE_SAMPLE_US) ?: return false
        // The way there and the way back can each be a keyframe further than the reach.
        val neededUs = 2 * REACH_US / rate * host.speed
        return heldUs() >= 2 * neededUs
    }

    /**
     * Reads the file before the keyframe and hands what runs there to the actor. The reads stand
     * elsewhere when this returns: [OpenSession.readsAway], set from [lastRead], says where they were.
     * [news] takes what a packet says about the container.
     */
    suspend fun look(worker: Worker, epoch: Generation, lastRead: Map<Int, Long>, news: (PlayerPacket) -> Unit) {
        val tracks = tracks()
        val landed = landedUs
        val from = fromUs()
        val heldAtStartUs = heldUs()
        session.readsAway.value = HashMap(lastRead)
        // The actor takes back its wish before it looks at readsAway, so one of the two sees the other.
        if (!session.linesWanted.value) {
            session.readsAway.value = null
            return
        }
        val found = ArrayList<PlayerPacket>()
        try {
            var bytes = 0L
            var complete = false
            session.stallWatch.begin()
            try {
                session.source.seekToKeyframe(Pts(from))
                while (bytes < MOST_BYTES && session.linesWanted.value && !worker.quiesceRequested && heldUs() >= heldAtStartUs / 2) {
                    val packet = session.source.readPacket()
                    if (packet == null) {
                        complete = true
                        break
                    }
                    session.stallWatch.progress()
                    val atUs = (packet.dts ?: packet.pts)?.micros
                    complete = packet.streamIndex == measured && atUs != null && atUs >= landed
                    bytes += packet.sizeBytes
                    news(packet)
                    if (tracks.any { it.index == packet.streamIndex } && packet.runsAt(landed)) found += packet else packet.close()
                    if (complete) break
                }
            } finally {
                session.stallWatch.end()
            }
            // Cut short by a seek or a recording. The next seek asks again.
            if (!session.linesWanted.value || worker.quiesceRequested) return
            session.linesWanted.value = false
            if (complete) {
                lookedFromUs = from
                lookedFor = tracks.mapTo(HashSet()) { it.index }
            }
            val lines = tracks.map { track -> linesOf(track, found.filter { it.streamIndex == track.index }, landed, epoch) }
                .filter { it.cues.isNotEmpty() || it.events.isNotEmpty() }
            if (lines.isNotEmpty()) host.onActor { host.adoptLines(session, epoch, lines) }
        } catch (failure: Exception) {
            throwIfOwnCancellation(failure)
            // The player does without the line. A source that is really gone says so on the way back.
            if (!worker.quiesceRequested) session.linesWanted.value = false
            io.github.yuroyami.kiteplayer.KiteLog.log("kiteplayer", "the look for the running subtitle line ended: ${failure.message}")
        } finally {
            found.forEach { it.close() }
        }
    }

    /** Decodes [packets] of [track] with a decoder of its own, so the lane's own keeps its state. */
    private suspend fun linesOf(track: PlayerStreamInfo, packets: List<PlayerPacket>, atUs: Long, epoch: Generation): FoundLines {
        if (packets.isEmpty()) return FoundLines(track, emptyList(), emptyList())
        val cues = ArrayList<SubtitleCue>()
        session.backendSession.subtitleDecoders.firstNotNullOfOrNull { it.create(track) }?.let { decoder ->
            try {
                decoder.flush(epoch)
                // The null packet at the end gives a cue that the decoder held for the next one.
                for (packet in packets + null) {
                    var taken = false
                    var tries = 0
                    while (!taken && tries++ < SENDS) {
                        taken = decoder.send(packet)
                        while (true) cues += decoder.receive().ifEmpty { break }
                    }
                }
            } finally {
                decoder.close()
            }
        }
        cues.sortBy { it.startMicros }
        closeOpenCues(cues)
        val events = if (track.codec.lowercase() in ASS_CODECS) packets.mapNotNull(::typesetEventOf) else emptyList()
        return FoundLines(track, cues.filter { it.endMicros > atUs }, events)
    }

    /** A packet with no length, as a Blu-ray picture has, can run until the next one. */
    private fun PlayerPacket.runsAt(atUs: Long): Boolean {
        val start = pts?.micros ?: return false
        val length = duration?.micros?.takeIf { it > 0 } ?: return true
        return start + length > atUs
    }

    /** The tracks of the container that a subtitle lane shows. The captions in a picture are not among them. */
    private fun tracks(): List<PlayerStreamInfo> {
        val queues = session.subtitleQueuesInUse
        if (queues.isEmpty()) return emptyList()
        return session.source.streams.filter { stream -> queues.any { it.streamIndex == stream.index } }
    }

    /** Where the look starts: the reach before the keyframe, less on a stream with many bytes a second. */
    private fun fromUs(): Long {
        val seconds = (newestUs - landedUs) / 1_000_000.0
        val fitsUs = if (seconds < 0.5 || bytesRead <= 0) REACH_US else (MOST_BYTES / 2 / (bytesRead / seconds) * 1_000_000).toLong()
        return maxOf(landedUs - fitsUs.coerceIn(LEAST_REACH_US, REACH_US), floorUs())
    }

    /** A part of an ordered edition shows nothing from before it. */
    private fun floorUs(): Long = if (session.timeline == null) 0L else host.itemFloorUs(session).coerceAtLeast(0L)

    /** Whether every line of [tracks] from the reach before the keyframe on was read before, and is still kept. */
    private fun knows(tracks: List<PlayerStreamInfo>): Boolean {
        val needed = maxOf(landedUs - REACH_US, floorUs() + CONTIGUOUS_US)
        val known = session.linesReadFromUs
        if (known != NO_POSITION && known <= needed) return true
        // The lines that were thrown away since move what a look covered as well.
        return tracks.all { it.index in lookedFor } && maxOf(lookedFromUs, session.linesDroppedToUs) <= needed
    }

    private fun heldUs(): Long =
        session.selectedQueues().minOfOrNull { if (it.isEndOfStream) Long.MAX_VALUE else it.bufferedUs } ?: 0L

    companion object {
        /** How far before the keyframe the look starts, and how long after it the line is still of use. */
        const val REACH_US = 10_000_000L
        const val LEAST_REACH_US = 1_000_000L

        /** The most the look reads, in bytes. */
        const val MOST_BYTES = 32L * 1024 * 1024

        /** Two reads less than this apart leave out no line worth a look. */
        const val CONTIGUOUS_US = 1_000_000L

        /** How much media must have been read before the speed of the link counts. */
        const val RATE_SAMPLE_US = 500_000L

        private const val SENDS = 4
    }
}

/** One event of an ASS track for the typesetter: its bytes and its timing in milliseconds. */
internal fun typesetEventOf(packet: PlayerPacket): TypesetOp.Event? {
    val startUs = packet.pts?.micros ?: return null
    val durationUs = packet.duration?.micros?.takeIf { it > 0 } ?: PlaybackCore.TYPESET_DEFAULT_HOLD_MICROS
    return TypesetOp.Event(packet.copyBytes(), startUs / 1000, durationUs / 1000)
}
