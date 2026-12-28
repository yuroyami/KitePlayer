@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.network

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * How fast the network delivered the bytes of one reader and of every reader it opened, such as
 * the segments of an HLS playlist (#376).
 *
 * Recent bytes weigh more: each [HALF_LIFE_BYTES] halves the weight of what came before. Downloads
 * can run at the same time, one per rendition, so [add] may come from several threads.
 */
internal class DownloadMeter(
    /** Whether a player reads these bytes, so that the downloads of the app give way to them (#1807). */
    val forPlayer: Boolean = true,
) {
    private class Sums(val bytes: Double, val nanos: Double, val counted: Long)

    private val sums = AtomicReference(Sums(0.0, 0.0, 0L))

    /** [bytes] arrived after a wait of [took] for the network. */
    fun add(bytes: Int, took: Duration) {
        if (bytes <= 0) return
        val nanos = took.inWholeNanoseconds.coerceAtLeast(0L).toDouble()
        val keep = 0.5.pow(bytes / HALF_LIFE_BYTES)
        while (true) {
            val old = sums.load()
            val new = Sums(old.bytes * keep + bytes, old.nanos * keep + nanos, old.counted + bytes)
            if (sums.compareAndSet(old, new)) return
        }
    }

    /** The bytes measured so far, whatever their weight now. */
    fun measuredBytes(): Long = sums.load().counted

    /** Bits per second, recent bytes weighing most, or null before [MIN_BYTES] were measured. */
    fun bitsPerSecond(): Long? {
        val now = sums.load()
        if (now.counted < MIN_BYTES || now.nanos <= 0.0) return null
        return (now.bytes * 8.0 * 1_000_000_000.0 / now.nanos).toLong()
    }

    private companion object {
        /** Bytes after which an earlier byte counts half as much. */
        const val HALF_LIFE_BYTES = 1_048_576.0

        /** Bytes to measure before the figure means anything: a few seconds of a low variant, so a low start ends soon (#1694). */
        const val MIN_BYTES = 262_144L
    }
}

/**
 * Copies [body] into [pipe] and tells [meter] how fast the bytes arrived. [since], when the request
 * went out, must come from [clock].
 *
 * The clock starts at the first chunk, which is not measured: counted from the send, the connection
 * setup and the wait for the first byte were inside the first chunk's time, and a fast link far
 * away read slower than it is, which kept the player below variants it could carry (#861).
 *
 * A write that waits for the reader stops the measure. While it waits, the bytes pile up in the
 * client and the system below, and they would then arrive at once and read as a faster network than
 * the real one. The measure starts again after [RESUME_AFTER] of copying with no such wait, when the
 * backlog has gone through. A network-paced read returns in under a millisecond, so only time can
 * say that, not how slow one chunk was (#861).
 *
 * The bytes of a resource that is [arriving], such as a low-latency segment, come as fast as the
 * server makes them. A chunk that came after a wait of more than [MADE_AFTER] says how long the
 * making took and nothing of the network, so only the chunks that follow it at once count (#1406).
 *
 * While a player waits for these bytes, the downloads of the app wait (#1807). Not so for one that is [endless], such
 * as a radio station, whose bytes are waited for all the time, nor for one that is [arriving].
 */
internal suspend fun copyMeasured(
    body: ByteReadChannel,
    pipe: ByteChannel,
    meter: DownloadMeter,
    since: TimeMark,
    clock: TimeSource = TimeSource.Monotonic,
    arriving: Boolean = false,
    endless: Boolean = false,
) {
    if (!meter.forPlayer || arriving || endless) return copy(body, pipe, meter, since, clock, arriving, null)
    NetworkTurns.asPlayer { copy(body, pipe, meter, since, clock, arriving = false, it) }
}

private suspend fun copy(
    body: ByteReadChannel,
    pipe: ByteChannel,
    meter: DownloadMeter,
    since: TimeMark,
    clock: TimeSource,
    arriving: Boolean,
    turn: NetworkTurns.Response?,
) {
    val chunk = ByteArray(COPY_CHUNK_BYTES)
    var waitStarted = since
    var measuring = true
    var first = true
    var lastPipeWait: TimeMark? = null
    while (true) {
        turn?.waits()
        val count = body.readAvailable(chunk, 0, chunk.size)
        turn?.came()
        if (count < 0) return
        if (count == 0) continue
        val waited = waitStarted.elapsedNow()
        if (measuring && !first && !(arriving && waited > MADE_AFTER)) meter.add(count, waited)
        first = false
        val writeStarted = clock.markNow()
        pipe.writeFully(chunk, 0, count)
        val writing = writeStarted.elapsedNow()
        turn?.given(writing)
        if (writing > PIPE_WAIT) {
            measuring = false
            lastPipeWait = clock.markNow()
        } else if (!measuring && lastPipeWait!!.elapsedNow() >= RESUME_AFTER) {
            measuring = true
        }
        waitStarted = clock.markNow()
    }
}

private const val COPY_CHUNK_BYTES = 65_536

/** A write that takes longer than this waited for the reader. A busy machine only ends a measure early. */
private val PIPE_WAIT: Duration = 10.milliseconds

/** Copying this long with no write that waited for the reader ends a stop of the measure (#861). */
private val RESUME_AFTER: Duration = 1.seconds

/** A wait longer than this for the next bytes of a resource still being written was for the bytes to exist (#1406). */
private val MADE_AFTER: Duration = 50.milliseconds
