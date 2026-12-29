package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.RecordingOptions
import io.github.yuroyami.kiteplayer.RecordingSinkFactory
import io.github.yuroyami.kiteplayer.StreamRecordingState
import io.github.yuroyami.kiteplayer.StreamRecordingStatus
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Where the files of a stream recording go: [path] with a number from the second on, or what [sinks] makes. */
internal class RecordingPlace(private val path: String?, private val sinks: RecordingSinkFactory?) {
    /** The path of file [part], or null when it goes to a sink. */
    fun pathOf(part: Int): String? {
        if (path == null || part == 1) return path
        val name = path.lastIndexOfAny(charArrayOf('/', '\\')) + 1
        val dot = path.lastIndexOf('.').takeIf { it > name } ?: path.length
        return path.substring(0, dot) + "-" + part + path.substring(dot)
    }

    fun sinkOf(part: Int) = checkNotNull(sinks).open(part)
}

/**
 * One recording with a reader of its own (#1537). [open] opens the item as an open of playback does, given a watch
 * that its reader tells of arriving bytes, and a listener for what the backend warns of. Its first argument is the key of
 * the stream run to open, or null for the item as it is.
 */
internal class StreamRecorder(
    private val place: RecordingPlace,
    private val options: RecordingOptions,
    private val uri: String,
    private val program: Int?,
    /** False when the app asked for one run of the stream. */
    private val asksNoRun: Boolean,
    private val stallTimeout: Duration,
    private val clock: MonotonicClock,
    private val calm: CoroutineContext,
    private val warn: (PlaybackWarning) -> Unit,
    private val open: suspend (String?, StallWatch, (PlaybackWarning) -> Unit) -> BackendSession,
) {
    val state = MutableStateFlow(
        StreamRecordingState(
            if (options.start == null) StreamRecordingStatus.Connecting else StreamRecordingStatus.Waiting, emptyList(), Duration.ZERO, 0L, null,
        ),
    )

    private val parts = ArrayList<String>()
    private var bytes = 0L

    /** The length of the opens before this one, and the times of the packets of this one. */
    private var earlierUs = 0L
    private var firstUs: Long? = null
    private var lastUs = 0L
    private var toldUs = Long.MIN_VALUE

    /** False once an open read a film, which has an end and is not read again after a break. */
    private var live = true

    /** The stream run that opens next, or null for the item as it is, which begins at its first run or at the live edge. */
    private var run: String? = null

    /** Whether an earlier open read a live stream. */
    private var wasLive = false

    /** What the backend said when a file ended by itself. */
    private var stoppedBecause: String? = null

    private fun tell(status: StreamRecordingStatus, error: PlaybackError? = null) {
        state.value = StreamRecordingState(status, parts.toList(), recordedUs().microseconds, bytes, error)
    }

    private fun recordedUs() = earlierUs + (firstUs?.let { lastUs - it } ?: 0L)

    /** Says how the recording ended. A cancellation is a stop, and what was written stays. */
    fun ended(failure: Throwable?) {
        val error = failure?.takeIf { it !is CancellationException }?.let(::typed)
        tell(if (error == null) StreamRecordingStatus.Finished else StreamRecordingStatus.Failed, error)
    }

    suspend fun run() {
        options.start?.let { waitUntil(it) }
        var lostAt: Long? = null
        while (true) {
            tell(StreamRecordingStatus.Connecting)
            val before = bytes
            val failure = try {
                val next = readOnce()
                if (next != null) {
                    // Another run is another codec, so it has a file of its own (#706).
                    earlierUs = recordedUs()
                    firstUs = null
                    run = next
                    lostAt = null
                    continue
                }
                // A programme that is to go on until a time by the clock may only have broken off.
                if (!live || options.end == null) return
                null
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                cancelled
            } catch (failure: Exception) {
                failure
            }
            earlierUs = recordedUs()
            firstUs = null
            run = null
            if (bytes > before) lostAt = null
            val now = clock.nanos()
            val since = lostAt ?: now.also { lostAt = it }
            val lost = failure == null || live && typed(failure).let { it is PlaybackError.SourceUnavailable || it is PlaybackError.SourceStalled }
            if (!lost || (now - since).nanoseconds >= options.retryFor) {
                if (failure == null) return
                throw failure
            }
            tell(StreamRecordingStatus.Connecting)
            delay(RETRY_PAUSE)
        }
    }

    /** Waits until the clock of the device says [at]. In steps, because a device that slept did not count its wait. */
    suspend fun waitUntil(at: Instant) {
        while (true) {
            val left = at - Clock.System.now()
            if (!left.isPositive()) return
            delay(left.coerceAtMost(CLOCK_STEP).coerceAtLeast(1.milliseconds))
        }
    }

    private fun typed(failure: Throwable): PlaybackError =
        (failure as? PlaybackException)?.error ?: PlaybackError.SourceUnavailable(uri, failure, failure.message)

    /** Reads one open to its end. Answers the stream run that follows what it read, or null. */
    private suspend fun readOnce(): String? = coroutineScope {
        val watch = StallWatch(clock)
        val session = open(run, watch) { warning ->
            // The recording tells of its own end in its state.
            if (warning is PlaybackWarning.RecordingStopped) stoppedBecause = warning.reason else warn(warning)
        }
        var stalled: Duration? = null
        var next: String? = null
        val guard = launch(calm) {
            while (true) {
                delay(STALL_POLL)
                val quiet = watch.stalledFor() ?: continue
                if (quiet < stallTimeout) continue
                stalled = quiet
                session.source.interrupt()
                return@launch
            }
        }
        try {
            readInterruptibly(session) {
                try {
                    val read = copy(session.source, watch)
                    stalled?.let { throw PlaybackException(PlaybackError.SourceStalled(uri, it)) }
                    next = session.source.streamRuns?.takeIf { asksNoRun && read }?.let { it.runs.getOrNull(it.playing + 1)?.key }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    stalled?.let { throw PlaybackException(PlaybackError.SourceStalled(uri, it)) }
                    throw failure
                } finally {
                    // An interrupt must not run after the close that follows.
                    withContext(NonCancellable) { guard.cancelAndJoin() }
                }
            }
        } finally {
            guard.cancel()
        }
        next
    }

    /** What is recorded: the picture, and each sound and text of its programme. */
    private fun chosen(source: PlayerMediaSource): Set<Int> {
        val streams = programCandidates(source.streams, source.programs, chooseProgram(source.programs, source.streams, program))
        val pictures = streams.filter { it.kind == TrackKind.Video && !it.isCoverArt }
        val picture = pictures.firstOrNull { it.isDefault } ?: pictures.firstOrNull()
        val rest = streams.filter { it.kind == TrackKind.Audio || it.kind == TrackKind.Subtitle }
        return (listOfNotNull(picture) + rest).mapTo(LinkedHashSet()) { it.index }
    }

    /** Copies [source] to its end, and answers false when it is what an earlier open recorded already. */
    private suspend fun copy(source: PlayerMediaSource, watch: StallWatch): Boolean {
        val recording = source as? RecordingCapable ?: throw unsupported()
        val streams = chosen(source)
        if (streams.isEmpty()) throw PlaybackException(PlaybackError.NotMedia(uri, "it has no picture, no sound and no text to record"))
        source.selectStreams(streams)
        live = source.duration == null || source.realTime || source.liveWindow != null
        // The programme ended while nobody listened, and what the server still has of it was recorded already.
        if (wasLive && !live) return false
        wasLive = live
        val files = Files(recording)
        try {
            var added = false
            while (true) {
                currentCoroutineContext().ensureActive()
                files.keepOne(lastUs)
                watch.begin()
                val packet = try {
                    source.readPacket()
                } finally {
                    watch.end()
                } ?: return true
                packet.use {
                    bytes += packet.sizeBytes
                    packet.pts?.micros?.let { at ->
                        if (firstUs == null) {
                            firstUs = at
                            lastUs = at
                        }
                        lastUs = maxOf(lastUs, at)
                    }
                    if (packet.newStreams != null) added = chosen(source) != streams
                }
                // A file takes no new track once it has begun, so a sound that starts late begins another file.
                val fresh = files.follow(lastUs, bytes, due = added)
                if (fresh && added) {
                    added = false
                    source.selectStreams(chosen(source))
                }
                if (fresh || lastUs - toldUs !in 0..TELL_EVERY_US) {
                    toldUs = lastUs
                    tell(StreamRecordingStatus.Recording)
                }
            }
        } finally {
            files.finish()
        }
    }

    /** The files that one open writes. */
    private inner class Files(private val recording: RecordingCapable) {
        /** The time of the first packet read for the file, or null before that. */
        private var beganUs: Long? = null
        private var beganBytes = 0L
        private var began = false

        /** The next file was asked for, and begins at the next keyframe. */
        private var asked = false
        private var opened: String? = null

        /** Starts a file when none is written: the first one, or one after a file that the backend gave up. */
        fun keepOne(nowUs: Long) {
            if (recording.recordingPath != null) return
            // The place takes nothing, so another file there would end the same way.
            if (began && nowUs - (beganUs ?: nowUs) < WORTH_ANOTHER_US) throw PlaybackException(PlaybackError.Internal("the recording ended: ${stoppedBecause ?: "the file could not be written"}"))
            asked = false
            opened = null
            val part = parts.size + 1
            val path = place.pathOf(part)
            val name = if (path != null) {
                path.also { refusing { recording.startRecording(it) } }
            } else {
                val sink = place.sinkOf(part)
                try {
                    refusing { recording.startRecording(sink) }
                } catch (failure: Exception) {
                    val _ = runCatching { sink.close() }
                    throw failure
                }
                sink.name
            }
            begin(name, null)
        }

        private fun begin(name: String, nowUs: Long?) {
            parts += name
            began = true
            beganUs = nowUs
            beganBytes = bytes
        }

        private inline fun refusing(start: () -> Unit) = try {
            start()
        } catch (refused: UnsupportedOperationException) {
            throw unsupported(refused)
        } catch (refused: IllegalArgumentException) {
            throw PlaybackException(PlaybackError.ConfigurationInvalid(refused.message ?: "the recording cannot be written there"))
        }

        /** Asks for the next file when it is time, and answers true once it has begun. */
        fun follow(nowUs: Long, bytesNow: Long, due: Boolean): Boolean {
            if (!asked) {
                val from = beganUs ?: nowUs.also { beganUs = it }
                val long = options.partDuration?.let { nowUs - from >= it.inWholeMicroseconds } == true
                val big = options.partBytes?.let { bytesNow - beganBytes >= it } == true
                if (!due && !long && !big) return false
                val part = parts.size + 1
                val path = place.pathOf(part)
                if (path != null) recording.splitRecording(path) else recording.splitRecording { place.sinkOf(part).also { opened = it.name } }
                asked = true
                return false
            }
            val next = place.pathOf(parts.size + 1)?.takeIf { it == recording.recordingPath } ?: opened ?: return false
            asked = false
            opened = null
            begin(next, nowUs)
            return true
        }

        /** Finishes the last file. One that nothing went into is gone, and no part of the recording. */
        fun finish() {
            if (recording.recordingPath == null) return
            try {
                recording.stopRecording()
            } catch (_: IllegalStateException) {
                val _ = parts.removeLastOrNull()
            }
        }
    }

    private fun unsupported(refused: Exception? = null) =
        PlaybackException(PlaybackError.ConfigurationInvalid(refused?.message ?: "this backend cannot record a stream"))

    private companion object {
        val RETRY_PAUSE = 2.seconds
        val CLOCK_STEP = 10.seconds
        val STALL_POLL = 500.milliseconds
        const val TELL_EVERY_US = 500_000L
        const val WORTH_ANOTHER_US = 10_000_000L
    }
}
