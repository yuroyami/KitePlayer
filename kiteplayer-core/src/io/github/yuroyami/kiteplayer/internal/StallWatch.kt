@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MonotonicClock
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.atomicfu.atomic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long the engine has waited for a source without progress.
 *
 * The demux worker marks each packet read with [begin] and [end], and the session's reader calls
 * [progress] when bytes arrive. The actor reads [stalledFor] and ends the session at
 * `BufferPolicy.stallTimeout`. The demux lane writes and the actor reads, so the fields are atomic.
 */
internal class StallWatch(private val clock: MonotonicClock) {
    private val waits = atomic(0)
    private val sinceNanos = atomic(0L)

    /** When media last arrived, or when the wait began. */
    private val mediaNanos = atomic(0L)

    /** A source call starts to wait. */
    fun begin() {
        progress()
        waits.incrementAndGet()
    }

    /** The source call returned. */
    fun end() {
        waits.decrementAndGet()
    }

    /** Bytes arrived, so the wait counts again from now. */
    fun progress() {
        val now = clock.nanos()
        mediaNanos.value = now
        sinceNanos.value = now
    }

    /**
     * A playlist arrived, whose segments are at most [target] long. A live stream reads its playlist again
     * for ever, so that is progress only while the next segment can still be on its way (#1895).
     */
    fun playlist(target: Duration) {
        val now = clock.nanos()
        if ((now - mediaNanos.value).nanoseconds <= target * SEGMENTS_ON_THE_WAY) sinceNanos.value = now
    }

    /** How long the current wait has gone without progress, or null when nothing waits. */
    fun stalledFor(): Duration? =
        if (waits.value > 0) (clock.nanos() - sinceNanos.value).coerceAtLeast(0L).nanoseconds else null

    /** Whether bytes arrived within the last [time]. */
    fun arrivedWithin(time: Duration): Boolean = (clock.nanos() - mediaNanos.value).nanoseconds < time

    private companion object {
        const val SEGMENTS_ON_THE_WAY = 3
    }
}

/**
 * The session's reader around the item's own. It tells [watch] each time bytes arrive, and so does
 * every reader that [openRelated] makes, such as the segments of an HLS playlist. The playlists
 * themselves count only as [StallWatch.playlist] says. Those readers add
 * their bytes to [related] too.
 */
internal class ProgressReportingMediaIo(
    private val upstream: MediaIo,
    private val watch: StallWatch,
    val related: RelatedTraffic = RelatedTraffic(),
    /** True for a reader that [openRelated] made, whose bytes count in [related]. */
    private val isRelated: Boolean = false,
) : MediaIo {
    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType
    override val isForwardOnlyFile: Boolean get() = upstream.isForwardOnlyFile

    /** The longest segment of the playlist that this reader turned out to read, or null for any other file. */
    private var target: Duration? = null
    private var started = false

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int =
        upstream.read(into, offset, length).also { count ->
            if (count > 0) {
                if (isRelated && !started) target = targetOf(into, offset, count)
                started = true
                target?.let(watch::playlist) ?: watch.progress()
                if (isRelated) related.bytes.addAndGet(count.toLong())
            }
        }

    /** The target duration of the media playlist that starts in these bytes, or null when they start none. */
    private fun targetOf(bytes: ByteArray, offset: Int, count: Int): Duration? {
        if (count < PLAYLIST_START.length || PLAYLIST_START.indices.any { bytes[offset + it] != PLAYLIST_START[it].code.toByte() }) return null
        val head = bytes.decodeToString(offset, offset + minOf(count, PLAYLIST_HEAD))
        if (TARGET_TAG !in head) return null
        return head.substringAfter(TARGET_TAG).takeWhile { it.isDigit() }.toIntOrNull()?.seconds
    }

    override suspend fun seek(position: Long) = upstream.seek(position)

    /** Each read is the upstream's, so its tags are too (#423). */
    override fun takeTags(): Map<String, String>? = upstream.takeTags()

    /** The upstream's stream runs, which this reader does not change (#706). */
    @HiddenFromObjC
    @get:JvmSynthetic
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    override val streamRuns: io.github.yuroyami.kiteplayer.MediaIoRuns? get() = upstream.streamRuns

    override suspend fun openRelated(uri: String): MediaIo? {
        val opened = upstream.openRelated(uri) ?: return null
        related.opens.incrementAndGet()
        return ProgressReportingMediaIo(opened, watch, related, isRelated = true)
    }

    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? {
        val opened = upstream.openRelated(uri, offset, length) ?: return null
        related.opens.incrementAndGet()
        return ProgressReportingMediaIo(opened, watch, related, isRelated = true)
    }

    override fun close() = upstream.close()

    private companion object {
        const val PLAYLIST_START = "#EXTM3U"
        const val TARGET_TAG = "#EXT-X-TARGETDURATION:"
        const val PLAYLIST_HEAD = 1024
    }
}

/**
 * What the readers that a session's reader opened for its media have done: how many opened, and
 * how many bytes they delivered. A session whose media reads other addresses, such as an HLS
 * playlist and its segments, has a main reader whose bytes do not map onto the timeline.
 */
internal class RelatedTraffic {
    val opens = atomic(0)
    val bytes = atomic(0L)
}
