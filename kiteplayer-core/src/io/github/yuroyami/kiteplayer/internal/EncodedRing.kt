package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedRenderCallback
import io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The buffer between the engine and a passthrough device: whole encoded units, each with its
 * timestamp and the decoded frames it carries (#180).
 *
 * It stands where the PCM ring stands, behind the same [AudioRingHandle], so the clock, the flush
 * and the drain of `AudioPlayback` work unchanged. [format] is the decoded format the receiver
 * plays, and every count here is in its frames. The PCM members have no meaning for compressed
 * bytes: [write] refuses, and the gain, the ceiling and the limiter do nothing, because the
 * receiver owns the volume.
 *
 * The device's writer is an ordinary thread on Android, not a real-time callback, so a short lock
 * guards the queue.
 */
internal class EncodedRing(
    override val format: AudioFormat,
    /** How much sound the queue holds before [offer] refuses, in microseconds. */
    private val capacityUs: Long,
    /**
     * Units the receiver wants in one piece (#1188): TrueHD goes out in groups. Fewer than this many
     * wait for the rest, until the stream has ended.
     */
    private val unitsPerWrite: Int = 1,
) : AudioRingHandle, EncodedRenderCallback {

    private class Queued(val pts: Pts, val bytes: ByteArray, val frames: Int)

    private val lock = SynchronizedObject()
    private val units = ArrayDeque<Queued>()
    private var queuedFrames = 0L
    private var queuedBytes = 0L
    private var lastAnchor: AudioAnchor? = null
    private var held = false
    private var ending = false
    private var started = false

    /** The queue ran dry and has given nothing since, so this dry spell is already counted (#1188). */
    private var dry = false
    private var underrunCount = 0L

    override val underruns: Long get() = synchronized(lock) { underrunCount }
    override val limitedFrames: Long get() = 0L
    override val bufferedFrames: Int get() = synchronized(lock) { queuedFrames.coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
    override val bufferedUs: Long get() = synchronized(lock) { framesToMicros(queuedFrames, format.sampleRate) }

    /**
     * Adds one whole unit of [frames] decoded frames that starts at [pts]. False when the queue
     * already holds [capacityUs] of sound or [MAX_BYTES], and the caller waits and offers it again.
     */
    fun offer(pts: Pts, bytes: ByteArray, frames: Int): Boolean = synchronized(lock) {
        if (units.isNotEmpty() && framesToMicros(queuedFrames, format.sampleRate) >= capacityUs) return false
        // The file says how long a unit plays, so the time alone would not bound the memory.
        if (units.isNotEmpty() && queuedBytes + bytes.size > MAX_BYTES) return false
        units.addLast(Queued(pts, bytes, frames))
        queuedFrames += frames
        queuedBytes += bytes.size
        true
    }

    override fun onRender(destination: EncodedSinkBuffer, maxUnits: Int, startNanos: Long): Int = synchronized(lock) {
        if (held) return 0
        if (!ending && units.size < minOf(unitsPerWrite, maxUnits)) {
            if (started && !dry) underrunCount++
            dry = true
            return 0
        }
        var written = 0
        var frames = 0
        var last: Queued? = null
        while (written < maxUnits) {
            val next = units.firstOrNull() ?: break
            if (next.bytes.size > destination.remainingBytes) break
            destination.write(next.bytes, 0, next.bytes.size)
            units.removeFirst()
            queuedFrames -= next.frames
            queuedBytes -= next.bytes.size
            frames += next.frames
            written++
            last = next
        }
        if (last == null) return 0
        started = true
        dry = false
        // The device only fills its buffer, so nothing dates the sound yet (#1156).
        if (startNanos == EncodedRenderCallback.NOT_STARTED) return frames
        // The end of the last unit written is heard once the units before it have played.
        val endPts = Pts(last.pts.micros + framesToMicros(last.frames.toLong(), format.sampleRate))
        lastAnchor = AudioAnchor(endPts, startNanos + framesToMicros(frames.toLong(), format.sampleRate) * 1_000L)
        frames
    }

    override fun write(source: FloatArray, sourceOffset: Int, frames: Int, pts: Pts?): Int =
        error("a passthrough output takes encoded units, not samples")

    override fun anchor(): AudioAnchor? = synchronized(lock) { lastAnchor }

    /** The receiver owns the volume, so the gain does nothing here. */
    override fun setGain(target: Float) {}

    override fun setCeiling(ceiling: Float) {}

    /** A compressed stream cannot fade, so a hold stops handing units at once and is silent at once. */
    override fun hold(held: Boolean) {
        synchronized(lock) { this.held = held }
    }

    override val silent: Boolean get() = synchronized(lock) { held }

    override fun markEnding() {
        synchronized(lock) { ending = true }
    }

    override fun flush() {
        synchronized(lock) {
            units.clear()
            queuedFrames = 0
            queuedBytes = 0
            lastAnchor = null
            ending = false
            started = false
            dry = false
        }
    }

    /** For tests: the units waiting, oldest first. */
    internal val waitingUnits: Int get() = synchronized(lock) { units.size }

    private companion object {
        /** Several seconds of the heaviest sound a receiver takes. */
        const val MAX_BYTES = 8L shl 20
    }
}
