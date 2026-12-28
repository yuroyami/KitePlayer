package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A recording that reads its item for itself, which [KitePlayer.recordStream] starts (#1537). Nothing the player does
 * touches it: the viewer can seek, pause or watch something else meanwhile.
 */
public class StreamRecording internal constructor(
    /** What the recording does now, and what it has made so far. */
    public val state: StateFlow<StreamRecordingState>,
    private val job: Job,
    private val end: () -> Unit,
) {
    /**
     * Ends the recording and returns once its last file is whole. For one that ended already it returns at once. The
     * state it returns says whether the recording failed.
     */
    @Throws(Exception::class)
    public suspend fun stop(): StreamRecordingState {
        end()
        job.join()
        return state.value
    }

    /** Returns once the recording ended: at its end by the clock, with its stream, or with a failure. */
    @Throws(Exception::class)
    public suspend fun awaitEnd(): StreamRecordingState {
        job.join()
        return state.value
    }
}

/** What a [StreamRecording] did up to now. */
public class StreamRecordingState internal constructor(
    public val status: StreamRecordingStatus,
    /** The files made so far, in order, the one that is written now included. For a sink it is [RecordingSink.name]. */
    public val parts: List<String>,
    /** How much of the media was recorded, over all the files. */
    public val recorded: Duration,
    /**
     * How many bytes of picture, sound and text were read. The recording reads them beside the player, so over a network
     * this is about what it costs on top of playback. A segment that came out of [NetworkConfig.segmentStore] counts too.
     */
    public val bytesRead: Long,
    /** Why the recording failed, or null. The files in [parts] are whole all the same. */
    public val error: PlaybackError?,
) {
    /** [recorded] in milliseconds. For Java, which cannot read a [Duration]. */
    public val recordedMillis: Long get() = recorded.inWholeMilliseconds

    override fun toString(): String =
        "StreamRecordingState(status=$status, parts=$parts, recorded=$recorded, bytesRead=$bytesRead, error=$error)"
}

/** See [StreamRecordingState.status]. */
public enum class StreamRecordingStatus {
    /** The start by the clock has not come. */
    Waiting,

    /** The stream is opened, for the first time or again after it was lost. */
    Connecting,

    /** The stream is read and written. */
    Recording,

    /** The recording ended, and its files are whole. */
    Finished,

    /** The recording ended early. [StreamRecordingState.error] says why. */
    Failed,
}

/** When a [StreamRecording] runs and how it cuts its files. */
public class RecordingOptions(
    /** When to begin, by the clock of the device, or null for now. The stream opens then and not before. */
    public val start: Instant? = null,
    /** When to end, or null to go on until the stream ends or [StreamRecording.stop]. */
    public val end: Instant? = null,
    /** Starts another file at the first keyframe after this much of the media. Null cuts by no length. */
    public val partDuration: Duration? = null,
    /** Starts another file at the first keyframe after this many bytes. Null cuts by no size. */
    public val partBytes: Long? = null,
    /**
     * How long the recording tries to reach a stream again that it lost, or that is not there yet. What is read after
     * that goes into another file, and a server that keeps the last seconds of a live stream may
     * give those a second time. A film that broke off is not read again.
     */
    public val retryFor: Duration = 30.seconds,
) {
    init {
        require(start == null || end == null || end > start) { "the recording ends at $end, before it starts at $start" }
        require(partDuration == null || partDuration.isPositive()) { "partDuration must be positive, was $partDuration" }
        require(partBytes == null || partBytes > 0) { "partBytes must be positive, was $partBytes" }
        require(!retryFor.isNegative()) { "retryFor must not be negative, was $retryFor" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is RecordingOptions && start == other.start && end == other.end &&
            partDuration == other.partDuration && partBytes == other.partBytes && retryFor == other.retryFor

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + end.hashCode()
        result = 31 * result + partDuration.hashCode()
        result = 31 * result + partBytes.hashCode()
        return 31 * result + retryFor.hashCode()
    }

    override fun toString(): String =
        "RecordingOptions(start=$start, end=$end, partDuration=$partDuration, partBytes=$partBytes, retryFor=$retryFor)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        start: Instant? = this.start,
        end: Instant? = this.end,
        partDuration: Duration? = this.partDuration,
        partBytes: Long? = this.partBytes,
        retryFor: Duration = this.retryFor,
    ): RecordingOptions = RecordingOptions(start, end, partDuration, partBytes, retryFor)
}

/** Makes the place of each file of a [StreamRecording] that writes to no path. */
public fun interface RecordingSinkFactory {
    /**
     * The place of file [part], which counts from 1. Called on the thread that reads, when the file begins. The
     * recording closes what this returns.
     */
    public fun open(part: Int): RecordingSink
}
