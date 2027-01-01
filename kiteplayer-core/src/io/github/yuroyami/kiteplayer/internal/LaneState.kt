@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioPlayback
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import kotlin.time.Duration
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Per stream, so the start rendezvous and the end of stream are decided per stream and not globally. */
internal enum class StreamStatus { Syncing, Ready, Playing, Draining, Eof }

/**
 * The six conditions end of stream is made of.
 *
 * Named separately because each is separately true, separately observable, and separately wrong when a
 * player gets it wrong: a file that stops a second early, one that never finishes, one that reports
 * underruns as it ends, or one that goes black on the last frame.
 */
internal class EndOfStreamState {
    /** The demuxer reached the end of the container. */
    var demuxerEnded: Boolean = false

    /** The audio decoder has reported the end of its stream. */
    var audioDecoderDrained: Boolean = false

    /** The video decoder has reported the end of its stream. */
    var videoDecoderDrained: Boolean = false

    /** When the audio lane was first asked to push its DSP tail out, so that wait is bounded too. */
    var tailRequestedNanos: Long = 0

    /** The tail wait was bounded out rather than answered, so the tail is gone and it was said. */
    var tailAbandoned: Boolean = false

    /** The decoders are done and the device is playing out what it already holds. */
    var draining: Boolean = false

    /** When [draining] flipped, so the wait for the ring to empty is bounded. */
    var drainStartedNanos: Long = 0

    /** The device has finished, or its drain was bounded out. */
    var sinkDrained: Boolean = false

    /** The drain was bounded out rather than finishing, which is a device that went away. */
    var drainFailed: Boolean = false

    /** The last frame stays on the screen, so a finished file looks finished rather than black. */
    var keepOpen: Boolean = false

    /** When the last cue stops being due, worked out once. Zero before that, and bounded. */
    var subtitleTailUntilNanos: Long = 0

    /** The subtitle lane has had its time, so the end is not held for it again. */
    var subtitleTailDone: Boolean = false

    fun reset() {
        demuxerEnded = false
        audioDecoderDrained = false
        videoDecoderDrained = false
        draining = false
        drainStartedNanos = 0
        tailRequestedNanos = 0
        tailAbandoned = false
        sinkDrained = false
        drainFailed = false
        keepOpen = false
        subtitleTailUntilNanos = 0
        subtitleTailDone = false
    }
}

/**
 * How long a video decoder has neither taken a packet nor given a picture (#1147). A codec that hangs
 * says nothing, so the picture stood still for ever while the player said it was playing. The time
 * counts only while no picture waits to be shown, because a decoder with a few output buffers takes
 * nothing until one of them leaves. The sound decode lane has one too, for a decoder that refuses a
 * packet and gives nothing (#1275). Each lane uses its own alone.
 */
internal class DecoderWatch(private val limit: Duration, private val clock: MonotonicClock) {
    private var idleNanos = 0L
    private var lastNanos = NEVER

    fun worked() {
        idleNanos = 0L
        lastNanos = NEVER
    }

    /** One more look at a decoder that did nothing. Throws once it did nothing for [limit]. */
    fun idle(pictureWaits: Boolean) {
        if (hangs(pictureWaits)) throw VideoDecoderRuntimeFailure("wait", IllegalStateException("it took no packet and gave no picture for $limit"))
    }

    /** One more look at a decoder that did nothing. True once it did nothing for [limit]. */
    fun hangs(outputWaits: Boolean = false): Boolean {
        if (outputWaits || limit.isInfinite()) {
            worked()
            return false
        }
        val now = clock.nanos()
        // A device that slept in between was not a decoder that hung, so one step counts for little.
        if (lastNanos != NEVER) idleNanos += (now - lastNanos).coerceIn(0L, MAX_STEP_NANOS)
        lastNanos = now
        if (idleNanos < limit.inWholeNanoseconds) return false
        worked()
        return true
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
        const val MAX_STEP_NANOS = 500_000_000L
    }
}

/** Marks the only worker failures safe for renderer-hardware recovery. */
internal class VideoDecoderRuntimeFailure(
    val operation: String,
    cause: Throwable,
) : RuntimeException("video decoder $operation failed: ${cause.message ?: cause::class.simpleName}", cause)

/**
 * The first timestamp of an epoch, published by whichever worker delivered it.
 *
 * Two fields with one writer and one reader: the timestamp is stored before the epoch that validates it,
 * so a reader either sees an epoch it does not recognise or a timestamp that belongs to it.
 */
internal class FirstTimestamp {
    private val epochValue = atomic(UNSET)
    private val ptsUs = atomic(0L)

    fun record(epoch: Generation, pts: Pts) {
        if (epochValue.value == epoch.value) return
        ptsUs.value = pts.micros
        epochValue.value = epoch.value
    }

    fun of(epoch: Generation): Pts? = if (epochValue.value == epoch.value) Pts(ptsUs.value) else null

    fun clear() {
        epochValue.value = UNSET
    }

    private companion object {
        const val UNSET = Long.MIN_VALUE
    }
}

/** How a worker ended. Null means it simply stopped; anything else is a failure the actor turns typed. */
internal class WorkerOutcome(val sessionToken: Long, val name: String, val cause: Throwable?)

/**
 * A change to what the source reads, which the actor asks for and the demux lane makes before its
 * next read (#455): the streams to [add] and to [remove], and, for a sound being fetched, where to
 * read back from, in the file's time.
 */
internal class ReadChange(val add: Set<Int>, val remove: Set<Int>, val readFromUs: Long?) {
    /** This change followed by [later], as one: the lane may make both at once. */
    fun then(later: ReadChange): ReadChange = ReadChange(
        add = (add - later.remove) + later.add,
        remove = (remove - later.add) + later.remove,
        readFromUs = listOfNotNull(readFromUs, later.readFromUs).minOrNull(),
    )

    /** This change once a seek moved the reads to [atUs]: what it reads again starts there too. */
    fun movedTo(atUs: Long): ReadChange = if (readFromUs == null) this else ReadChange(add, remove, atUs)
}

/** An audio file on its way into a session's source (#1297), and its place in an open of one stream run. */
internal class JoiningAudio(val input: ExternalAudioInput, val originUs: Long?, val untilUs: Long?)

/** Callers of a stop whose recording ends at [atUs], which the reads must reach by [deadlineNanos] on the player's clock (#1842). */
internal class RecordingStop(val atUs: Long, val deadlineNanos: Long, val replies: List<kotlinx.coroutines.CompletableDeferred<Unit>>)

/** A sound a switch is fetching, which must cover the position by [deadlineNanos] on the player's clock (#455). */
internal class ArrivingSound(val index: Int, val deadlineNanos: Long)

/** What the demux lane did about a full read-ahead with a selected stream that is not ready. */
internal enum class Relief {
    /** Nothing. The lane waits for room. */
    None,

    /** Packets were dropped, or a stream ended for now, so the budget is looked at again. */
    Freed,

    /** Nothing was freed, and the next read goes ahead all the same. */
    ReadOn,
}

/** The stream of the sound that is over for now, and whether it has [returned] with a packet since (#570). */
internal class SoundGap(val index: Int, val returned: Boolean)

/**
 * Interleaves a decoded buffer into what the ring wants, into one array reused across buffers.
 *
 * The array grows to the largest buffer seen and is reused after that. The conversion stage behind
 * the ring copies what it is given, so handing the same array over again is safe. The buffer
 * writes the layout itself through [AudioBuffer.copyInterleaved], which the FFmpeg backend decodes
 * straight into; a planar scratch here meant every sample was copied twice more.
 */
internal class Interleaver {
    private var interleaved = FloatArray(0)

    fun interleave(buffer: AudioBuffer): FloatArray {
        val values = buffer.frameCount * buffer.format.channels
        if (interleaved.size < values) interleaved = FloatArray(values)
        buffer.copyInterleaved(interleaved)
        return interleaved
    }
}

/**
 * Which status may follow which.
 *
 * The table is here rather than in a test because it is part of the engine's contract: a transition
 * outside it is a bug in the core, and the core records it instead of hiding it. Nothing throws on a
 * violation, because a wrong status is not worth crashing a player over, but the record makes the
 * simulation campaign able to fail on one.
 */
internal object StatusMachine {
    fun isLegal(from: PlaybackStatus, to: PlaybackStatus): Boolean = when (from) {
        PlaybackStatus.Idle -> to == PlaybackStatus.Opening
        PlaybackStatus.Opening -> to == PlaybackStatus.Paused || to == PlaybackStatus.Playing ||
            to == PlaybackStatus.Buffering || to == PlaybackStatus.Failed || to == PlaybackStatus.Idle
        PlaybackStatus.Buffering -> to != PlaybackStatus.Opening
        PlaybackStatus.Playing -> to != PlaybackStatus.Opening
        PlaybackStatus.Paused -> to != PlaybackStatus.Opening
        PlaybackStatus.Ended -> to == PlaybackStatus.Opening || to == PlaybackStatus.Buffering ||
            to == PlaybackStatus.Playing || to == PlaybackStatus.Paused || to == PlaybackStatus.Idle ||
            to == PlaybackStatus.Failed
        PlaybackStatus.Failed -> to == PlaybackStatus.Opening || to == PlaybackStatus.Idle
    }
}

/** An output that asked to be opened again, and why. The sink's lane sets it and the actor takes it (#563). */
internal class OutputChange(
    val playback: AudioPlayback,
    val detail: String,
    val replace: Boolean,
    /** The caller changed a setting, so the new output is taken whatever it opens as (#1267). */
    val setting: Boolean = false,
)

/**
 * Throws [failure] on when it is the cancellation of the coroutine that runs this, and returns
 * for anything else (#589). A `CancellationException` that code the engine called threw while
 * the engine still runs, an app's reader or factory among them, is that call's failure: the
 * actor read it as its own end and closed the player for good.
 */
internal suspend fun throwIfOwnCancellation(failure: Throwable) {
    if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
}

internal fun causeDetail(cause: Throwable): String =
    cause.message?.takeIf { it.isNotBlank() }?.let { ": ${redactUrisIn(it)}" }.orEmpty()

/** How many transport commands callers gave, and when the newest one came. */
internal class TransportStamp(val mark: Long, val atNanos: Long)

/**
 * The times of the pictures a decoder took packets of and has not given yet. The video lane changes it, and
 * [firstUs] can be read from any thread.
 */
internal class OwedPictures {
    private val times = ArrayList<Long>()
    private val first = kotlinx.atomicfu.atomic(Long.MAX_VALUE)

    /** When the first of them is due, or [Long.MAX_VALUE] when the decoder owes none. */
    val firstUs: Long get() = first.value

    fun took(ptsUs: Long) {
        times += ptsUs
        if (ptsUs < first.value) first.value = ptsUs
    }

    /** A decoder gives its pictures in the order they are shown, so one before [ptsUs] is not to come any more. */
    fun gave(ptsUs: Long) {
        times.removeAll { it <= ptsUs }
        first.value = times.minOrNull() ?: Long.MAX_VALUE
    }

    fun clear() {
        times.clear()
        first.value = Long.MAX_VALUE
    }
}
