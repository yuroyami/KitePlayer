@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.InspectedRun
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaInspection
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import kotlin.time.Duration.Companion.microseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

/**
 * Reads what an open would publish, and plays nothing.
 *
 * Opening a backend session builds no decoder: the session carries decoder FACTORIES, which are
 * lists rather than devices, so opening and closing one straight away is exactly a probe and costs
 * a container read. That is why this needs nothing new from a backend.
 */
internal suspend fun inspectMedia(
    backend: MediaBackend,
    media: MediaItem,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo? = { null },
    warn: (PlaybackWarning) -> Unit = {},
    context: io.github.yuroyami.kiteplayer.spi.OpenContext = io.github.yuroyami.kiteplayer.spi.OpenContext(),
    /**
     * The item each later stream run opens from (#1019), with [resolve] giving its reader as for an
     * external input: [media] before the caller gave it the reader of its first open.
     */
    unresolved: MediaItem = media,
    /** Whether the file's cover picture is read too (#1330). */
    cover: Boolean = false,
    /** How an item that is a list of streams is read (#1312). */
    lists: StreamListRules = StreamListRules(unresolved.io),
    /** Whether a file that does not state its length is read to find it (#1826). */
    exactDuration: Boolean = false,
    /** The length that the end of a Matroska file tells, which saves reading all of it. */
    atTheEnd: suspend () -> io.github.yuroyami.kiteplayer.Pts? = { null },
): MediaInspection =
    // A backend open may block its thread, so it never runs on the caller's (#202).
    withContext(blockingWorkDispatcher) {
        val looking = context.copy(readsPackets = false)
        val session = openForInspection(backend, media, looking, lists, resolve, warn)
        val first: MediaInspection
        val listed: io.github.yuroyami.kiteplayer.spi.SourceRuns?
        val wholeChapters: List<Chapter>?
        try {
            if (exactDuration && session.source.lacksLength && unresolved.growth == null) {
                ((if (session.source.lengthIsAtTheEnd) atTheEnd() else null) ?: session.source.measureDuration())?.let(session.source::learnDuration)
            }
            first = readInspection(session, media.clip).copy(
                coverArt = if (cover) readCover(session.source) else null,
                // A part of the file is one song already.
                songs = if (unresolved.clip != null || unresolved.parts.isNotEmpty()) emptyList() else songsInside(session.source.metadata, unresolved)?.entries.orEmpty().map { it.item },
            ).let { if (readFirstHdrPicture(session.source)) it.copy(tracks = session.source.toTracks()) else it }
            wholeChapters = session.source.partSource?.chaptersIn(media.clip)
            listed = session.source.streamRuns?.takeIf { !it.live && media.demux.streamRun == null }
        } finally {
            session.close()
        }
        if (listed == null || listed.runs.size < 2) return@withContext first
        val timeline = streamTimelineOf(media, listed)
        if (timeline == null) {
            // Only a finished stream that does not state the length of a run before its last has none.
            warn(
                PlaybackWarning.StreamRunSkipped(
                    media.uri,
                    (listed.runs.firstOrNull()?.duration?.micros ?: 0L).microseconds,
                    PlaybackError.NotMedia(media.uri, "the stream does not state the length of each run before its last"),
                ),
            )
            return@withContext first
        }
        val inspected = inspectRuns(backend, unresolved, looking, lists, resolve, warn, first, listed, timeline)
        // The files of an item of several are chapters of the whole (#1686).
        if (wholeChapters == null) inspected else inspected.copy(chapters = wholeChapters)
    }

internal suspend fun openForInspection(
    backend: MediaBackend,
    media: MediaItem,
    context: io.github.yuroyami.kiteplayer.spi.OpenContext,
    lists: StreamListRules,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo?,
    warn: (PlaybackWarning) -> Unit,
): BackendSession = try {
    // Each external input through the same reader rules as playback, and an input that
    // could not open is said, as at an open (#799).
    openWithExternalAudio(backend, media, context, lists, resolve).also { it.setWarningSink(warn) }
} catch (failure: CancellationException) {
    throw failure
} catch (failure: PlaybackException) {
    throw failure
} catch (failure: Throwable) {
    // Typed as open types a failure while the source opens, never the backend's own type.
    throw PlaybackException(PlaybackError.SourceUnavailable(media.uri, failure, failure.message))
}

/**
 * [first], the inspection of a stream in runs' first open, with each run of [timeline] listed
 * (#1019): its place and length on the item's timeline, and the tracks and chapters of an open of
 * it. The first open's own run is not opened again. A run that cannot be opened is left out with
 * [PlaybackWarning.StreamRunSkipped]. The item's tracks and chapters become those of the first run
 * listed, which a clip may make a later one, and a last run of no stated length gives the item's
 * length from its open.
 */
internal suspend fun inspectRuns(
    backend: MediaBackend,
    media: MediaItem,
    context: io.github.yuroyami.kiteplayer.spi.OpenContext,
    lists: StreamListRules,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo?,
    warn: (PlaybackWarning) -> Unit,
    first: MediaInspection,
    listed: io.github.yuroyami.kiteplayer.spi.SourceRuns,
    timeline: EditionTimeline,
): MediaInspection {
    val openedKey = listed.runs[listed.playing].key
    val runs = ArrayList<InspectedRun>()
    var lengthUs: Long? = timeline.lengthUs.takeIf { it != NO_RUN_END }
    for (run in timeline.runs) {
        val endUs = run.endUs.takeIf { it != NO_RUN_END }
        val tracks: Tracks
        val chapters: List<Chapter>
        var ownLengthUs: Long? = null
        val isWholeFirst = run.key == openedKey && media.clip == null && run.startUs == 0L && !run.cut
        if (isWholeFirst) {
            tracks = first.tracks
            chapters = first.chapters
        } else {
            val item = media.copy(clip = null, startPosition = null, demux = media.demux.copy(streamRun = run.key))
            var reader: io.github.yuroyami.kiteplayer.MediaIo? = null
            val session = try {
                reader = if (item.io == null) resolve(item) else null
                val owned = reader
                // The first open said what its external inputs gave, so a run's says nothing again.
                openWithExternalAudio(backend, if (owned == null) item else item.copy(io = { owned }), context, lists, resolve)
                    .also { it.setWarningSink {} }
            } catch (failure: CancellationException) {
                val _ = reader?.let { runCatching { it.close() } }
                throw failure
            } catch (failure: Throwable) {
                val _ = reader?.let { runCatching { it.close() } }
                val error = (failure as? PlaybackException)?.error
                    ?: PlaybackError.SourceUnavailable(media.uri, failure, failure.message)
                warn(PlaybackWarning.StreamRunSkipped(media.uri, run.atUs.microseconds, error))
                continue
            }
            try {
                tracks = session.source.toTracks()
                chapters = session.source.chapters.inClip(run.startUs, endUs)
                ownLengthUs = session.source.duration?.micros
            } finally {
                session.close()
            }
        }
        val runLengthUs = if (endUs != null) endUs - run.startUs else ownLengthUs?.let { (it - run.startUs).coerceAtLeast(0L) }
        if (endUs == null) lengthUs = runLengthUs?.let { run.atUs + it }
        val shiftUs = run.atUs
        runs += InspectedRun(
            start = run.atUs.microseconds,
            duration = runLengthUs?.microseconds,
            tracks = tracks,
            chapters = if (isWholeFirst) {
                chapters
            } else {
                chapters.map { chapter ->
                    chapter.copy(start = chapter.start + shiftUs.microseconds, end = chapter.end?.let { it + shiftUs.microseconds })
                }
            },
        )
    }
    val opening = runs.firstOrNull() ?: return first
    return first.copy(
        duration = lengthUs?.microseconds ?: first.duration.takeIf { media.clip == null },
        tracks = opening.tracks,
        chapters = opening.chapters,
        runs = runs,
    )
}

/** How many packets an inspection reads for a cover, which FFmpeg gives before every other packet. */
internal const val COVER_PACKET_LIMIT = 16

/** The cover picture of [source] as the file holds it, from the one packet it is in, or null (#1330). */
internal suspend fun readCover(source: io.github.yuroyami.kiteplayer.spi.PlayerMediaSource): io.github.yuroyami.kiteplayer.CoverArt? {
    val cover = source.streams.firstOrNull { it.isCoverArt } ?: return null
    source.selectStreams(setOf(cover.index))
    repeat(COVER_PACKET_LIMIT) {
        val packet = source.readPacket() ?: return null
        packet.use {
            if (it.streamIndex == cover.index) return io.github.yuroyami.kiteplayer.CoverArt(it.copyBytes(), coverMimeType(cover.codec))
        }
    }
    return null
}

/**
 * Reads up to the first picture of a finished HDR10 film, where its source finds HDR10+ (#1777). Answers whether [source] says more
 * than before. A film that cannot be read that far says so when it plays.
 */
private suspend fun readFirstHdrPicture(source: io.github.yuroyami.kiteplayer.spi.PlayerMediaSource): Boolean {
    val before = source.streams
    val film = before.firstOrNull { !it.isCoverArt && it.dynamicRange == io.github.yuroyami.kiteplayer.TrackDynamicRange.Hdr10 } ?: return false
    if (source.duration == null) return false
    try {
        source.selectStreams(setOf(film.index))
        repeat(COVER_PACKET_LIMIT) {
            val index = source.readPacket()?.use { it.streamIndex } ?: return source.streams != before
            if (index == film.index) return source.streams != before
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return false
    }
    return source.streams != before
}

/** The media type of a cover picture in [codec], as FFmpeg names its picture decoders. */
internal fun coverMimeType(codec: String): String? = when (codec.lowercase()) {
    "mjpeg", "jpeg", "jpegls" -> "image/jpeg"
    "png", "apng" -> "image/png"
    "bmp" -> "image/bmp"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "tiff" -> "image/tiff"
    else -> null
}

internal fun readInspection(session: BackendSession, clip: MediaClip?): MediaInspection {
    val source = session.source
    // The item's own length and chapters, counted from its clip's start (#456).
    val startUs = clip.startUs
    // A finished stream in runs is as long as its runs together (#706); its tracks are the first run's.
    val runs = source.streamRuns?.takeIf { clip == null && !it.live }?.runs
    val runsLength = runs?.mapNotNull { it.duration?.micros }?.takeIf { it.size == runs.size }?.sum()
    return MediaInspection(
        duration = runsLength?.microseconds ?: itemEndUs(clip.endUs, source)?.let { (it - startUs).coerceAtLeast(0L).microseconds },
        tracks = source.toTracks(),
        metadata = source.metadata,
        chapters = if (clip == null) source.chapters else source.chapters.inClip(startUs, clip.end?.inWholeMicroseconds),
        seekable = source.seekable,
        containerBitrateBps = source.containerBitrateBps,
        container = source.container,
        sizeBytes = source.sizeBytes,
        durationIsEstimate = runsLength == null && itemEndIsEstimate(clip.endUs, source),
    )
}
