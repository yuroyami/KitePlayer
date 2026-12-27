package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.BackendSession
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
 * edition that plays, or null. [shown] is what the player leaves of what a decoder gives.
 */
internal suspend fun readTrackLines(
    backend: MediaBackend,
    media: MediaItem,
    track: PlayerStreamInfo,
    timeline: EditionTimeline?,
    context: io.github.yuroyami.kiteplayer.spi.OpenContext,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo?,
    warn: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit,
    shown: (List<SubtitleCue>, PlayerStreamInfo) -> List<SubtitleCue>,
    found: suspend (List<SubtitleCue.Text>) -> Unit,
): List<SubtitleCue.Text> {
    // The sounds and subtitle files of their own have no part in a stream of the container.
    val alone = media.copy(externalAudio = emptyList(), externalSubtitles = emptyList())
    val all = ArrayList<SubtitleCue.Text>()
    val clip = media.clip?.takeIf { timeline == null }
    val fromUs = clip?.start?.inWholeMicroseconds ?: 0L
    val untilUs = clip?.end?.inWholeMicroseconds ?: NO_CLIP_END

    suspend fun read(opened: BackendSession, stream: PlayerStreamInfo, atUs: Long) {
        readInterruptibly(opened) {
            val reader = LineReader(opened, stream, shown)
            // A line that runs over the start of the clip began before it.
            val startUs = fromUs - atUs - LineLook.REACH_US
            // A run's own time counts from its start, and the clip is a stretch of all of them.
            reader.readAll(startUs, if (untilUs == NO_CLIP_END) NO_CLIP_END else untilUs - atUs) { lines ->
                val placed = if (timeline != null) {
                    linesOnTimeline(lines, timeline)
                } else {
                    lines.mapNotNull { it.onItemTime(fromUs - atUs, if (untilUs == NO_CLIP_END) NO_CLIP_END else untilUs - atUs) }
                }
                all += placed
                found(placed)
            }
        }
    }

    val first = openScanSession(backend, alone, context, resolve, warn)
    val places: List<ScanRunPlace>?
    val stream: PlayerStreamInfo
    try {
        stream = first.source.streams.firstOrNull { it.index == track.index && it.kind == TrackKind.Subtitle }
            ?: throw IllegalStateException("another open of this item does not list subtitle track ${track.index}")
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
            for ((index, place) in places.withIndex()) {
                if (place.atUs >= untilUs) break
                val ready = open
                open = null
                if (place.endUs != null && place.endUs <= fromUs) {
                    ready?.close()
                    continue
                }
                val session = ready ?: openScanSession(backend, alone.copy(demux = alone.demux.copy(streamRun = place.key)), context, resolve, warn)
                val runStream = if (index == 0) stream else sameTrackIn(session.source.streams, stream)
                if (runStream == null) session.close() else read(session, runStream, place.atUs)
            }
        } finally {
            open?.close()
        }
    }
    all.sortBy { it.startMicros }
    return closedLines(all)
}

/** The stream of a later run that goes on with [track]: the one in its language, or in its place. */
private fun sameTrackIn(streams: List<PlayerStreamInfo>, track: PlayerStreamInfo): PlayerStreamInfo? {
    val subtitles = streams.filter { it.kind == TrackKind.Subtitle }
    return subtitles.firstOrNull { it.index == track.index && it.language == track.language }
        ?: subtitles.firstOrNull { it.language == track.language }
}

/** Decodes one subtitle stream of [session] from end to end. */
private class LineReader(
    private val session: BackendSession,
    private val stream: PlayerStreamInfo,
    private val shown: (List<SubtitleCue>, PlayerStreamInfo) -> List<SubtitleCue>,
) {
    /** Reads what starts before [untilUs], and after [fromUs] where the source can seek, and gives it to [take] in parts. */
    suspend fun readAll(fromUs: Long, untilUs: Long, take: suspend (List<SubtitleCue.Text>) -> Unit) {
        val source = session.source
        source.selectStreams(setOf(stream.index))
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

    private companion object {
        /** How many lines go on their way at once, so a list fills while a long file is read. */
        const val PART = 50

        /** How often a decoder is offered a packet that it did not take. */
        const val SENDS = 4
    }
}
