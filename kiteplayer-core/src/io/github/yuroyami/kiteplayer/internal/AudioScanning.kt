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

/**
 * One scan of one audio track, or of one range of it. See [io.github.yuroyami.kiteplayer.scanAudio].
 *
 * The loop is the playback decode worker's, minus the queues and the epochs: offer each packet
 * until the decoder accepts it, taking buffers out in between, then drain with a null packet.
 *
 * A range seeks before the first read and stops at the first block that ends at or after its end.
 * A range that stopped early never drains the decoder, because there is nothing after it to want.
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
): AudioScanResult {
    // With the item's external audio inputs, so a track of one can be scanned (#392), each
    // reached through the same reader rules as playback, its failure said (#799).
    val session = openWithExternalAudio(backend, media, context, resolve).also { it.setWarningSink(warn) }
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
        val source = session.source
        val stream = if (track != null) {
            source.streams.firstOrNull { it.index == track.value && it.kind == TrackKind.Audio }
                ?: throw IllegalArgumentException("track ${track.value} is not an audio track of this media")
        } else {
            // The sound the player would play, so from the programme it would play (#505).
            val program = chooseProgram(source.programs, source.streams, media.demux.program)
            pickAudioStream(programCandidates(source.streams, source.programs, program), preferredLanguages)
                ?: throw IllegalArgumentException("this media has no audio track to scan")
        }
        source.selectStreams(setOf(stream.index))
        var decoder: AudioDecoder? = null
        for (factory in session.audioDecoders) {
            decoder = factory.create(stream)
            if (decoder != null) break
        }
        val active = decoder ?: throw UnsupportedOperationException("no audio decoder accepted track ${stream.index}")
        try {
            val interleaver = Interleaver()
            var frames = 0L
            var first: Pts? = null
            var end: Pts? = null
            // An item with a clip is scanned over its clip only, in the file's own times (#456).
            val clip = media.clip
            val clipFrom = clip?.start?.takeIf { it.isPositive() }?.let { Pts(it.inWholeMicroseconds) }
            val from = listOfNotNull(range?.from, clipFrom).maxOrNull()
            val untilMicros = listOfNotNull(range?.until?.micros, clip?.end?.inWholeMicroseconds).minOrNull()
            // The clip's end is the item's end, so a scan that stops there reached it (#672). A
            // range's own limit is not, unless the clip ends first.
            val clipEndIsTheLimit = clip?.end != null && untilMicros == clip.end.inWholeMicroseconds
            // A source that cannot seek reaches the clip by decoding forward, and what ends before
            // it is not handed on.
            val skipUntilMicros = if (range?.from == null && from != null && !source.seekable) from.micros else Long.MIN_VALUE
            var stoppedAtLimit = false
            suspend fun deliver(buffer: AudioBuffer) {
                try {
                    val count = buffer.frameCount
                    if (count <= 0) return
                    val finish = Pts(buffer.pts.micros + buffer.format.durationOf(count).micros)
                    if (finish.micros <= skipUntilMicros) return
                    val samples = interleaver.interleave(buffer)
                    if (first == null) first = buffer.pts
                    end = finish
                    if (untilMicros != null && finish.micros >= untilMicros) stoppedAtLimit = true
                    frames += count
                    sink.onAudio(buffer.pts, samples, count, buffer.format)
                } finally {
                    buffer.close()
                }
            }
            if (from != null && skipUntilMicros == Long.MIN_VALUE) source.seekToKeyframe(from)
            while (!stoppedAtLimit) {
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
            while (!stoppedAtLimit && !active.isDrained) {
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
            val reachedEnd = if (stoppedAtLimit) clipEndIsTheLimit else active.isDrained
            return AudioScanResult(TrackId(stream.index), frames, first, end, reachedEnd)
        } finally {
            active.close()
        }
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
