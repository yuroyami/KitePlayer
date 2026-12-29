package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioScanRange
import io.github.yuroyami.kiteplayer.AudioScanResult
import io.github.yuroyami.kiteplayer.AudioScanSink
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration.Companion.microseconds

/**
 * One scan of one audio track, or of one range of it. See [io.github.yuroyami.kiteplayer.scanAudio].
 *
 * The loop is the playback decode worker's, minus the queues and the epochs: offer each packet
 * until the decoder accepts it, taking buffers out in between, then drain with a null packet.
 *
 * A range seeks before the first read and stops at the first block that ends at or after its end.
 * A range that stopped early never drains the decoder, because there is nothing after it to want.
 *
 * A finished stream whose codec changes along it is scanned run after run, each in an open of its
 * own and each block dated on the item's timeline, from where its run starts (#1019). The range
 * and the clip are stretches of that timeline. Each open gets its own reader from [resolve], as an
 * open of playback does, so [media] is the item as the caller gave it.
 */
internal suspend fun scanMediaAudio(
    backend: MediaBackend,
    media: MediaItem,
    track: TrackId?,
    preferredLanguages: List<String>,
    range: AudioScanRange?,
    sink: AudioScanSink,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo? = { null },
    warn: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit = {},
    context: io.github.yuroyami.kiteplayer.spi.OpenContext = io.github.yuroyami.kiteplayer.spi.OpenContext(),
    /** Whether to read on once the source is open. A no ends the scan with [ScanRefused]. */
    wanted: (io.github.yuroyami.kiteplayer.spi.PlayerMediaSource, io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo) -> Boolean = { _, _ -> true },
): AudioScanResult {
    // With the item's external audio inputs, so a track of one can be scanned (#392), each
    // reached through the same reader rules as playback, its failure said (#799).
    val first = openScanSession(backend, media, context, resolve, warn)
    val source = first.source
    val stream = try {
        if (track != null) {
            source.streams.firstOrNull { it.index == track.value && it.kind == TrackKind.Audio }
                ?: throw IllegalArgumentException("track ${track.value} is not an audio track of this media")
        } else {
            // The sound the player would play, so from the programme it would play (#505).
            val program = chooseProgram(source.programs, source.streams, media.demux.program)
            pickAudioStream(programCandidates(source.streams, source.programs, program), preferredLanguages)
                ?: throw IllegalArgumentException("this media has no audio track to scan")
        }.also { if (!wanted(source, it)) throw ScanRefused() }
    } catch (failure: Throwable) {
        first.close()
        throw failure
    }
    // An item with a clip is scanned over its clip only (#456), and the clip's end is the item's
    // end, so a scan that stops there reached it (#672). A range's own limit is not, unless the
    // clip ends first.
    val clip = media.clip
    val clipFrom = clip?.start?.takeIf { it.isPositive() }?.inWholeMicroseconds
    val fromUs = listOfNotNull(range?.from?.micros, clipFrom).maxOrNull()
    val untilUs = listOfNotNull(range?.until?.micros, clip?.end?.inWholeMicroseconds).minOrNull()
    val clipEndIsTheLimit = clip?.end != null && untilUs == clip.end.inWholeMicroseconds
    val scan = AudioScan(sink, fromUs, untilUs, seekToFrom = range?.from != null)
    // A sound of an external input has a time of its own, so its file is scanned as one open.
    val places = if (stream.index >= EXTERNAL_AUDIO_STREAM_BASE) null else scanRunPlaces(media, source, warn)
    if (places == null) {
        scan.read(first, stream, offsetUs = 0L)
    } else {
        var session: io.github.yuroyami.kiteplayer.spi.BackendSession? = first
        try {
            for ((index, place) in places.withIndex()) {
                val opened = session
                session = null
                // A run that ends before the scan starts, or starts after it ends, is not opened.
                val before = fromUs != null && place.endUs != null && place.endUs <= fromUs
                val after = untilUs != null && place.atUs >= untilUs
                if (before || after) {
                    opened?.close()
                    if (after) break
                    continue
                }
                // A later run plays the media alone: external audio is the first open's.
                val runSession = opened ?: openScanSession(
                    backend,
                    media.copy(externalAudio = emptyList(), demux = media.demux.copy(streamRun = place.key)),
                    context, resolve, warn,
                )
                val runStream = if (index == 0) {
                    stream
                } else {
                    laterRunAudio(runSession.source.streams, stream.language, preferredLanguages)
                }
                if (runStream == null) {
                    runSession.close()
                    continue
                }
                scan.read(runSession, runStream, offsetUs = place.atUs - place.startUs, last = index == places.lastIndex, place)
                if (scan.stoppedAtLimit) break
            }
        } finally {
            session?.close()
        }
    }
    val reachedEnd = if (scan.stoppedAtLimit) clipEndIsTheLimit else scan.drained
    return AudioScanResult(TrackId(stream.index), scan.frames, scan.first, scan.end, reachedEnd)
}

/** The caller of a scan did not want what it opened. */
internal class ScanRefused : Exception("the scan is not wanted")

/** Opens [item] for a scan, its reader from [resolve] when that gives one. The reader goes with the session. */
internal suspend fun openScanSession(
    backend: MediaBackend,
    item: MediaItem,
    context: io.github.yuroyami.kiteplayer.spi.OpenContext,
    resolve: suspend (MediaItem) -> io.github.yuroyami.kiteplayer.MediaIo?,
    warn: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit,
): io.github.yuroyami.kiteplayer.spi.BackendSession {
    val reader = resolve(item)
    return try {
        val opened = if (reader == null) item else item.copy(io = io.github.yuroyami.kiteplayer.MediaIoFactory { reader })
        openWithExternalAudio(backend, opened, context, StreamListRules(item.io), resolve).also { it.setWarningSink(warn) }
    } catch (failure: Throwable) {
        // A reader the backend never took over is closed here; close tolerates a second call.
        if (reader != null) { val _ = runCatching { reader.close() } }
        throw failure
    }
}

/** Where one stream run lies on the item's timeline, in microseconds: [endUs] is null for a last run of no stated length. */
internal class ScanRunPlace(
    val key: String,
    val atUs: Long,
    val endUs: Long?,
    /** Where the run starts in its open, which only a clipped file of an item of several has later than zero (#1686). */
    val startUs: Long = 0L,
    /** Whether the open goes on past the run's end. */
    val cut: Boolean = false,
)

/**
 * The stream runs of [source]'s item that a scan reads one after another, or null when it reads
 * one open (#1019): an item that is not cut into runs, one that asks for a run itself, and a live
 * stream, which plays on as one open. A run with no stated length cannot place the runs after it,
 * so they are left out with [io.github.yuroyami.kiteplayer.PlaybackWarning.StreamRunSkipped].
 */
internal fun scanRunPlaces(
    media: MediaItem,
    source: io.github.yuroyami.kiteplayer.spi.PlayerMediaSource,
    warn: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit,
): List<ScanRunPlace>? {
    val listed = source.streamRuns?.takeIf { !it.live && it.playing == 0 } ?: return null
    if (media.demux.streamRun != null) return null
    val places = ArrayList<ScanRunPlace>()
    var atUs = 0L
    for ((index, run) in listed.runs.withIndex()) {
        val lengthUs = run.duration?.micros?.takeIf { it > 0L }
        places += ScanRunPlace(run.key, atUs, lengthUs?.let { atUs + it }, run.startsAtUs, run.isCut)
        if (lengthUs == null && index < listed.runs.lastIndex) {
            warn(
                io.github.yuroyami.kiteplayer.PlaybackWarning.StreamRunSkipped(
                    media.uri, atUs.microseconds,
                    io.github.yuroyami.kiteplayer.PlaybackError.NotMedia(
                        media.uri, "the stream does not state the length of the run before it, so the scan cannot place it",
                    ),
                ),
            )
            break
        }
        atUs += lengthUs ?: 0L
    }
    return places
}

/** The sound of a later stream run: the stream in the first run's [language], else the one an open would pick. */
private fun laterRunAudio(
    streams: List<io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo>,
    language: String?,
    preferredLanguages: List<String>,
): io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo? =
    language?.let { wanted -> streams.firstOrNull { it.kind == TrackKind.Audio && it.language == wanted } }
        ?: pickAudioStream(streams, preferredLanguages)

/**
 * What one scan has decoded so far, across the opens it reads. [fromUs] and [untilUs] are the
 * stretch it scans on the item's timeline; with [seekToFrom] an open seeks to [fromUs], and
 * otherwise a source that cannot seek reaches it by decoding forward.
 */
private class AudioScan(
    private val sink: AudioScanSink,
    private val fromUs: Long?,
    private val untilUs: Long?,
    private val seekToFrom: Boolean,
) {
    private val interleaver = Interleaver()
    var frames = 0L
        private set
    var first: Pts? = null
        private set
    var end: Pts? = null
        private set
    var stoppedAtLimit = false
        private set

    /** True when the decoder of the last open read reported its end. */
    var drained = false
        private set

    /**
     * Decodes [stream] of [session], whose times count from [offsetUs] on the item's timeline, and
     * closes the session. [last] is false for a stream run with another after it.
     */
    suspend fun read(session: io.github.yuroyami.kiteplayer.spi.BackendSession, stream: io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo, offsetUs: Long, last: Boolean = true, place: ScanRunPlace? = null) {
        readInterruptibly(session) { decode(session, stream, offsetUs, last, place) }
    }

    private suspend fun decode(session: io.github.yuroyami.kiteplayer.spi.BackendSession, stream: io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo, offsetUs: Long, last: Boolean, place: ScanRunPlace?) {
        val source = session.source
        source.selectStreams(setOf(stream.index))
        var decoder: AudioDecoder? = null
        for (factory in session.audioDecoders) {
            decoder = factory.create(stream)
            if (decoder != null) break
        }
        val active = decoder ?: throw UnsupportedOperationException("no audio decoder accepted track ${stream.index}")
        try {
            // Where this open starts and stops, in its own times.
            val localFrom = listOfNotNull(fromUs?.minus(offsetUs), place?.startUs).maxOrNull()?.takeIf { it > 0L }
            // A file of an item of several gives only the stretch that the item plays of it (#1686).
            val runFromUs = place?.takeIf { it.startUs > 0L }?.atUs ?: Long.MIN_VALUE
            val runUntilUs = place?.takeIf { it.cut }?.endUs ?: Long.MAX_VALUE
            var runEnded = false
            // A source that cannot seek reaches the start by decoding forward, and what ends before
            // it is not handed on.
            val skipUntilUs = if ((!seekToFrom || place != null) && localFrom != null && !source.seekable) localFrom + offsetUs else Long.MIN_VALUE
            suspend fun deliver(buffer: AudioBuffer) {
                try {
                    val whole = buffer.frameCount
                    if (whole <= 0) return
                    val bufferUs = buffer.pts.micros + offsetUs
                    if (bufferUs >= runUntilUs) {
                        runEnded = true
                        return
                    }
                    val rate = buffer.format.sampleRate
                    val leftOut = if (bufferUs < runFromUs) ((runFromUs - bufferUs) * rate / 1_000_000).coerceAtMost(whole.toLong()).toInt() else 0
                    val fits = if (runUntilUs == Long.MAX_VALUE) whole.toLong() else (runUntilUs - bufferUs) * rate / 1_000_000
                    val count = minOf(whole.toLong(), fits).toInt() - leftOut
                    if (count <= 0) return
                    val startUs = if (leftOut == 0) bufferUs else bufferUs + buffer.format.durationOf(leftOut).micros
                    val finishUs = startUs + buffer.format.durationOf(count).micros
                    if (finishUs <= skipUntilUs) return
                    val samples = interleaver.interleave(buffer).let { all ->
                        if (leftOut == 0) all else all.copyOfRange(leftOut * buffer.format.channels, (leftOut + count) * buffer.format.channels)
                    }
                    if (first == null) first = Pts(startUs)
                    end = Pts(finishUs)
                    if (untilUs != null && finishUs >= untilUs) stoppedAtLimit = true
                    frames += count
                    sink.onAudio(Pts(startUs), samples, count, buffer.format)
                } finally {
                    buffer.close()
                }
            }
            if (localFrom != null && skipUntilUs == Long.MIN_VALUE) source.seekToKeyframe(Pts(localFrom))
            while (!stoppedAtLimit && !runEnded) {
                currentCoroutineContext().ensureActive()
                val packet = source.readPacket() ?: break
                try {
                    if (packet.streamIndex != stream.index) continue
                    while (!active.send(packet)) {
                        deliver(active.receive() ?: error("decoder refused a packet and produced nothing; this violates the codec contract"))
                    }
                } finally {
                    packet.close()
                }
                while (true) deliver(active.receive() ?: break)
            }
            var idle = 0
            var ending = false
            while (!stoppedAtLimit && !runEnded && !active.isDrained) {
                currentCoroutineContext().ensureActive()
                if (!ending) {
                    ending = active.send(null)
                    if (!ending) deliver(active.receive() ?: error("decoder refused to drain and produced nothing"))
                    continue
                }
                val buffer = active.receive()
                if (buffer != null) {
                    idle = 0
                    deliver(buffer)
                } else if (!active.isDrained && ++idle > MAX_IDLE_RECEIVES) {
                    break
                }
            }
            drained = (active.isDrained || runEnded) && last
        } finally {
            active.close()
        }
    }
}

/**
 * Runs [read] over [session], which nothing else reads, and closes it after. A cancellation of the
 * caller ends a read that is waiting inside the backend.
 */
internal suspend fun readInterruptibly(session: io.github.yuroyami.kiteplayer.spi.BackendSession, read: suspend () -> Unit) {
    // A read can block its thread inside the backend, where a cancellation cannot reach it, so
    // the caller's cancellation is linked to the source's interrupt for the whole scan (#411). A
    // child job is cancelled the moment its parent is, even while this thread is blocked, and its
    // handler runs on the thread that cancelled. It is detached before the session closes, because
    // an interrupt must never run after the close, and the detach takes the lock the handler holds
    // while it interrupts: completing the link does not wait for a handler already running on
    // another thread, so the close could otherwise run under it (#714).
    val link = currentCoroutineContext()[Job]?.let { Job(it) }
    val linkLock = kotlinx.atomicfu.locks.SynchronizedObject()
    var linked = true
    link?.invokeOnCompletion { cause ->
        if (cause != null) kotlinx.atomicfu.locks.synchronized(linkLock) { if (linked) session.source.interrupt() }
    }
    try {
        read()
    } catch (failure: Throwable) {
        // An interrupted read fails with the backend's own error; the caller asked for a cancellation.
        currentCoroutineContext().ensureActive()
        throw failure
    } finally {
        kotlinx.atomicfu.locks.synchronized(linkLock) { linked = false }
        link?.complete()
        session.close()
    }
}

/** A platform codec may answer null a few times while its worker catches up; beyond this it is stuck. */
private const val MAX_IDLE_RECEIVES = 10_000
