package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaAttachment
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reads every line of [track], a stream of [media]'s container, through an open of its own, and plays
 * nothing (#1636). The lines are on the item's timeline, sorted by start. [found] gets the lines of
 * each stretch as it is read, some of them still open.
 *
 * It follows the scan of a sound: a stream in runs is read run after run, each in an open of its own,
 * [resolve] gives each open its reader, and a clip is read over its stretch. [timeline] is the ordered
 * edition that plays, or null. [shown] is what the player leaves of what a decoder gives. A track that
 * [asPackets] answers true for is not decoded, and comes as its packets (#1635). With [playing], [track] counts in the file
 * that plays, and every other file gives the track that is most like it.
 */
internal suspend fun readTrackLines(
    backend: MediaBackend,
    media: MediaItem,
    track: Int,
    timeline: EditionTimeline?,
    context: io.github.yuroyami.kiteplayer.spi.OpenContext,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo?,
    warn: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit,
    shown: (List<SubtitleCue>, PlayerStreamInfo) -> List<SubtitleCue>,
    found: suspend (List<SubtitleCue.Text>) -> Unit = {},
    asPackets: (PlayerStreamInfo) -> Boolean = { false },
    playing: PlayingTrack? = null,
): TrackLines {
    // The sounds and subtitle files of their own have no part in a stream of the container.
    val alone = media.copy(externalAudio = emptyList(), externalSubtitles = emptyList())
    val all = ArrayList<SubtitleCue.Text>()
    val payloads = ArrayList<ByteArray>()
    var packets = false
    val clip = media.clip?.takeIf { timeline == null }
    val fromUs = clip?.start?.inWholeMicroseconds ?: 0L
    val untilUs = clip?.end?.inWholeMicroseconds ?: NO_CLIP_END

    suspend fun read(opened: BackendSession, stream: PlayerStreamInfo, atUs: Long, place: ScanRunPlace? = null) {
        readInterruptibly(opened) {
            val reader = LineReader(opened, stream, shown, payloads.takeIf { packets })
            // A line that runs over the start of the clip began before it.
            val fileUs = place?.startUs ?: 0L
            val startUs = maxOf(fromUs - atUs, 0L) + fileUs - LineLook.REACH_US
            // A file of an item of several gives only the stretch that the item plays of it (#1686).
            val runEndUs = if (place?.cut == true) fileUs + checkNotNull(place.endUs) - place.atUs else NO_CLIP_END
            // A run's own time counts from its start, and the clip is a stretch of all of them.
            reader.readAll(startUs, if (untilUs == NO_CLIP_END) runEndUs else minOf(runEndUs, untilUs - atUs + fileUs)) { lines ->
                val placed = if (timeline != null) {
                    linesOnTimeline(lines, timeline)
                } else {
                    lines.mapNotNull { it.onItemTime(fileUs, runEndUs)?.onItemTime(fromUs - atUs, if (untilUs == NO_CLIP_END) NO_CLIP_END else untilUs - atUs) }
                }
                all += placed
                found(placed)
            }
        }
    }

    val first = openScanSession(backend, alone, context, resolve, warn)
    val places: List<ScanRunPlace>?
    val stream: PlayerStreamInfo
    val wanted: StreamChoice.Like
    val exactIn: String?
    val fonts: List<MediaAttachment>
    try {
        val subtitles = first.source.streams.filter { it.kind == TrackKind.Subtitle }
        wanted = playing?.track ?: subtitles.firstOrNull { it.index == track }?.let { StreamChoice.Like(it, subtitles.indexOf(it), sameLanguageOnly = true) }
            ?: throw IllegalArgumentException("track $track is not a subtitle track of the media")
        stream = wanted.stream
        // What an open with no run named plays is the first one.
        exactIn = if (playing != null) playing.run else first.source.streamRuns?.let { it.runs[it.playing].key }
        packets = asPackets(stream)
        fonts = if (packets) first.source.attachments.filter { it.isFont } else emptyList()
        places = if (timeline == null) scanRunPlaces(alone, first.source, warn) else null
    } catch (failure: Throwable) {
        first.close()
        throw failure
    }
    if (places == null) {
        read(first, stream, atUs = 0L)
    } else {
        var open: BackendSession? = first
        try {
            for (place in places) {
                if (place.atUs >= untilUs) break
                val ready = open
                open = null
                if (place.endUs != null && place.endUs <= fromUs) {
                    ready?.close()
                    continue
                }
                val session = ready ?: openScanSession(backend, alone.copy(demux = alone.demux.copy(streamRun = place.key)), context, resolve, warn)
                val runStream = if (place.key == exactIn) {
                    session.source.streams.firstOrNull { it.index == stream.index && it.kind == TrackKind.Subtitle }
                } else {
                    matchingStream(wanted, session.source.streams)
                }
                if (runStream == null) session.close() else read(session, runStream, place.atUs, place)
            }
        } finally {
            open?.close()
        }
    }
    all.sortBy { it.startMicros }
    return TrackLines(stream, if (packets) all else closedLines(all), payloads, fonts)
}

/** What [readTrackLines] read of [stream]: its lines, and with the packets [payloads] the bytes that each stands for. */
internal class TrackLines(
    val stream: PlayerStreamInfo,
    val lines: List<SubtitleCue.Text>,
    val payloads: List<ByteArray>,
    val fonts: List<MediaAttachment>,
)

/** A track of the file [run] of an item, which plays, for a read of the same track in all of its files. */
internal class PlayingTrack(val track: StreamChoice.Like, val run: String?)

/** Decodes one subtitle stream of [session] from end to end. */
private class LineReader(
    private val session: BackendSession,
    private val stream: PlayerStreamInfo,
    private val shown: (List<SubtitleCue>, PlayerStreamInfo) -> List<SubtitleCue>,
    /** Where the packets go, or null to decode them. */
    private val payloads: MutableList<ByteArray>?,
) {
    /** Reads what starts before [untilUs], and after [fromUs] where the source can seek, and gives it to [take] in parts. */
    suspend fun readAll(fromUs: Long, untilUs: Long, take: suspend (List<SubtitleCue.Text>) -> Unit) {
        val source = session.source
        source.selectStreams(setOf(stream.index))
        if (payloads != null) return takePackets(payloads, fromUs, untilUs, take)
        val decoder = session.subtitleDecoders.firstNotNullOfOrNull { it.create(stream) }
            ?: throw UnsupportedOperationException("no subtitle decoder accepted track ${stream.index}")
        var waiting = ArrayList<SubtitleCue.Text>()
        suspend fun receiveAll() {
            while (true) {
                val decoded = decoder.receive().ifEmpty { break }
                shown(decoded, stream).filterIsInstanceTo<SubtitleCue.Text, _>(waiting)
            }
        }
        suspend fun offer(packet: PlayerPacket?) {
            var tries = 0
            do {
                val taken = decoder.send(packet)
                receiveAll()
            } while (!taken && tries++ < SENDS)
        }
        try {
            if (fromUs > 0 && source.seekable) source.seekToKeyframe(Pts(fromUs))
            while (true) {
                currentCoroutineContext().ensureActive()
                val packet = source.readPacket() ?: break
                var past = false
                try {
                    if (packet.streamIndex != stream.index) continue
                    past = packet.pts?.let { it.micros >= untilUs } == true
                    if (!past) offer(packet)
                } finally {
                    packet.close()
                }
                if (past) break
                if (waiting.size >= PART) {
                    take(waiting)
                    waiting = ArrayList()
                }
            }
            offer(null)
            if (waiting.isNotEmpty()) take(waiting)
        } finally {
            decoder.close()
        }
    }

    private suspend fun takePackets(payloads: MutableList<ByteArray>, fromUs: Long, untilUs: Long, take: suspend (List<SubtitleCue.Text>) -> Unit) {
        val source = session.source
        val lines = ArrayList<SubtitleCue.Text>()
        if (fromUs > 0 && source.seekable) source.seekToKeyframe(Pts(fromUs))
        while (true) {
            currentCoroutineContext().ensureActive()
            val packet = source.readPacket() ?: break
            var past = false
            try {
                if (packet.streamIndex != stream.index) continue
                val start = packet.pts?.micros ?: continue
                past = start >= untilUs
                if (!past) {
                    val length = packet.duration?.micros?.takeIf { it > 0 }
                    lines += rawLine(start, if (length == null) SubtitleCue.OPEN_END else start + length, payloads.size)
                    payloads += packet.copyBytes()
                }
            } finally {
                packet.close()
            }
            if (past) break
        }
        take(closedRawLines(lines))
    }

    private companion object {
        /** How many lines go on their way at once, so a list fills while a long file is read. */
        const val PART = 50

        /** How often a decoder is offered a packet that it did not take. */
        const val SENDS = 4
    }
}
