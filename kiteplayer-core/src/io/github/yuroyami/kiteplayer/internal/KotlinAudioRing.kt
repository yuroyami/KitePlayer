@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import kotlinx.atomicfu.atomic
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetchAt
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The portable implementation of [AudioRingHandle]: the buffer between the engine and the audio
 * device, in Kotlin.
 *
 * One producer, the audio feeder coroutine. One consumer, the device's real-time callback. No mutex
 * anywhere: the two sides share monotonically increasing frame counters plus two sequence-counter
 * publications, which is enough for a single-producer single-consumer ring.
 *
 * Its size makes the device's period invisible to the rest of the player. A device that asks for
 * 512 frames at a time and one that asks for 4096 look identical from the engine's side.
 *
 * ### Where this one runs, and where it does not
 *
 * This is the implementation for every target, and on macOS arm64 it is no longer
 * the one the device path uses; there the C ring in `kiteplayer-rt` is. It is not dead code and it
 * cannot be deleted: `commonMain` targets js and wasmJs, which can never contain C, and it is the
 * only oracle the C ring can be checked against. This must be stated
 * plainly rather than left for a reader to discover, and it is stated again in
 * `AudioRingTest`'s KDoc and in the README, because a green total quietly covering a ring the shipped
 * path does not use is exactly the substitution this project forbids. The total is deliberately
 * not quoted here: a number in a comment is one more thing that can go stale, and the point does not
 * depend on which number it is.
 *
 * ### The device thread never waits for the feeder
 *
 * This ring is the device path on Android and on the desktop JVM, so its real-time side follows
 * the C ring's protocol. Each timestamp segment has its own sequence counter, [publishAnchor] walks
 * the segments at most once, and a slot that the feeder is changing ends the walk: the anchor is
 * then dated from the last segment the callback resolved, and [segmentGiveups] counts it. A single
 * counter over the whole ring once made the callback spin for as long as the feeder was
 * descheduled between its two stores (#221).
 *
 * ### Why the anchor lives here
 *
 * The audio clock is the master clock, and it must answer "what media timestamp is audible right
 * now". The only code that knows is the device callback: it is told when the buffer it is filling
 * will be heard. So the callback publishes the pair (how far the media has played, the instant it
 * gets there), and the core anchors its clock from that pair directly.
 *
 * This is why there is no device latency subtracted anywhere in this class. The deadline already
 * accounts for it. ffplay instead estimates the latency as two device periods, which is wrong on
 * most backends and produces a fixed audio delay for the whole session that nothing corrects.
 *
 * The pair is published with a sequence counter rather than as an allocated object, because the
 * publisher is a real-time audio thread and must not allocate.
 *
 * ### The boundary convention
 *
 * A sample is an interval, not an instant, so pairing one with a time needs a stated convention, and
 * the two ends of that interval are a sample period apart. The published pair is the media time at
 * the playhead boundary: the timestamp of the last real sample handed over plus one sample period,
 * which reads as "the media has been played up to here", taken at the instant that boundary is
 * reached. Pairing a sample's own start timestamp with the moment it finishes instead is the same
 * class of mistake as guessing the device latency, one sample period of it, in the same direction,
 * for the whole session.
 *
 * ### Why one timestamp mapping is not enough
 *
 * Frame indices become media timestamps through a small ring of ordered segments, each of which says
 * "the frame at this index carries this timestamp, and the frames after it follow at the sample
 * rate". One mapping cannot describe the ring, because the feeder can write a discontinuity while
 * older samples are still queued: a seek landing or a real gap in the file gives it a timestamp that
 * does not continue the previous one, and the queued samples still need the previous one to be
 * dated. Overwriting a single mapping misdates everything the device has not played yet, which shows
 * up as a clock that jumps to the new position a whole buffer early.
 *
 * Four segments is more than a real file needs in flight, the storage is preallocated, and the ring
 * is published under its own sequence counter, because the side that resolves against it is the
 * real-time thread.
 */
internal class KotlinAudioRing(
    override val format: AudioFormat,
    val capacityFrames: Int,
) : AudioRingHandle {
    private val channels = format.channels

    init {
        require(capacityFrames > 0) { "capacityFrames must be positive, was $capacityFrames" }
        require(channels > 0) { "channels must be positive, was $channels" }
        // Checked in Long BEFORE the narrowing multiply: a wrapped Int here either throws from
        // FloatArray with a confusing size or, worse, allocates a small array every write then
        // indexes past. This mirrors the C ring's own guard.
        require(capacityFrames.toLong() * channels.toLong() <= Int.MAX_VALUE.toLong()) {
            "ring of $capacityFrames frames x $channels channels does not fit an array"
        }
    }

    private val data = FloatArray(capacityFrames * channels)

    /**
     * Scratch the render scales into, so the gain never writes back into [data].
     *
     * [data] is the producer's storage. Scaling it in place would multiply samples the feeder may
     * still be wrapping around into, and would make a frame's value depend on when it was read.
     * The render copies out, scales the copy, and hands that over.
     *
     * One capacity's worth is always enough: a render can never take more frames than the ring
     * holds, because `toRead` is bounded by what has been written and not yet consumed. Sized once
     * here because the device's thread may not allocate.
     */
    private val renderScratch = FloatArray(capacityFrames * channels)

    /**
     * The gain the device's callback multiplies by, and the slope it walks there at.
     *
     * ### Why the gain lives HERE and not in the pipeline
     *
     * It used to be the last stage of `AudioPipeline`, applied by the feeder as it converted a
     * buffer on its way INTO this ring. That is a write-side gain, and a write-side gain cannot
     * reach audio that is already buffered: every frame in the ring keeps whatever volume was set
     * when it was written. So a volume change was inaudible until the ring drained past it, which
     * is at least 200 ms by the ring's own sizing policy and, on an Android device whose
     * `AudioTrack` buffer sets the depth, three to six times that.
     *
     * Measured before the move, in `VolumeLatencyTest`: lag equals ring depth plus the ramp,
     * exactly, at every depth tested. Read-side gain makes the lag one device period instead,
     * without making the ring shallower, which is what the depth is for.
     *
     * ### The ramp, and why the slope is a field
     *
     * A gain that jumps is a step in the waveform and a step is a click, so the applied gain walks
     * towards the wanted one at a fixed slope: the whole range takes [GAIN_RAMP_DURATION] and a
     * smaller change proportionally less. The slope is what the click depends on, not the duration.
     *
     * [gainTarget] is written by whatever thread calls [setGain] and read by the device's callback,
     * so it is atomic. [gainCurrent] belongs to the callback alone.
     */
    private val gainTarget = atomic(1f)
    private var gainCurrent = 1f

    /**
     * False until the first frame is rendered, and what stops a fresh ring fading IN.
     *
     * A ring opened while muted, or at a low volume, has [gainCurrent] at unity and a target
     * somewhere below it, so its first render would walk down across a whole ramp of real audio.
     * That is a burst of near-full-scale sound at exactly the moment the user asked for silence.
     * `GainStage.adoptRamp` existed for the same reason on the pipeline side and is gone with it.
     *
     * Snapping instead of walking is right here and only here: no audio has been heard yet, so
     * there is no step in the waveform and nothing to click. Consumer-private, and read and written
     * only inside the render, so the engine never races the device for it.
     */
    private var gainStarted = false
    private val gainSlopePerFrame: Float = 1f / gainRampFrames(format.sampleRate)

    /**
     * The peak limiter's state (#504), the mirror of the `lim_` fields of the C ring.
     *
     * The render limits frame `s` with the mean of [limitHeld] over the box of frames
     * `[s, s + lookahead)`, where the held value of frame `j` is the smallest gain any frame in
     * `[j - lookahead + 1, j]` needs to stay within full scale. Every box that holds a frame `k`
     * therefore holds only values at or below the gain `k` needs, so the mean reaches it by the time
     * `k` plays, and it walks there at most 1/lookahead of the range per frame. A frame not yet in
     * the ring counts as needing nothing until it arrives.
     *
     * [limitReset] is how [flush] reaches the rest: it raises the flag and the render starts the
     * limiter over at its next call, so only the render ever writes the plain fields. The arrays are
     * sized here because the device's thread may not allocate.
     */
    private val limitReset = atomic(true)

    /** How loud a sample may leave, set by [setCeiling] and read once by each render's [limit] (#612). */
    private val limitCeiling = atomic(1f)
    private val limitedCount = atomic(0L)
    private val limitLookahead: Int = limitLookaheadFrames(format.sampleRate)
    private val limitRelease: Float = 1f / limitReleaseFrames(format.sampleRate)
    private var limitGain = 1f
    private var limitEntered = 0L
    private var limitSum = 0.0
    private var limitReduced = 0
    private var limitOutSlot = 0
    private var limitInSlot = 0
    private var limitQueueHead = 0
    private var limitQueueCount = 0
    private val limitHeld = FloatArray(limitLookahead)
    private val limitQueueGain = FloatArray(limitLookahead)
    private val limitQueueFrame = LongArray(limitLookahead)

    /** The loudest the frames waiting in the ring can leave the gain walk unfolded; see [applyGain]. */
    private var limitScale = 1f

    /** Whether [hold] holds the sound. Written by the session owner, read by the render. */
    private val holding = atomic(false)

    /** Whether a held ring has reached silence. Stored by every render; see [silent]. */
    private val silentNow = atomic(false)

    /** Total frames ever written by the feeder. Only the feeder advances it. */
    private val written = atomic(0L)

    /** Total frames ever handed to the device. Only the callback advances it. */
    private val consumed = atomic(0L)

    private val underrunCount = atomic(0L)

    /**
     * Set when the feeder knows no more audio is coming.
     *
     * Silence handed to the device after this point is the end of the media, not a failure to keep up,
     * so it is not counted as an underrun. Without this distinction every file reports a handful of
     * underruns as it finishes, which makes the counter useless for spotting the real thing.
     */
    private val ending = atomic(false)

    // The feeder's map from absolute frame index to media timestamp, as up to MAX_SEGMENTS ordered
    // segments. Written by the feeder, read by the callback. Arrays rather than objects, because the
    // side that reads them is a real-time thread that must not allocate. Each slot is published by
    // its own sequence counter, odd while the feeder changes it, and every element is read
    // atomically so that the closing counter read cannot pass the payload reads. The standard
    // library's arrays load and store each element with sequential consistency on every target,
    // which is that order; atomicfu's own array type is deprecated for removal (#417).
    private val segmentStartFrame = AtomicLongArray(MAX_SEGMENTS)
    private val segmentPtsUs = AtomicLongArray(MAX_SEGMENTS)
    private val segmentSlotSeq = AtomicLongArray(MAX_SEGMENTS)

    /** Segments ever appended. The live segments are the indices from [segmentsRetired] up to this. */
    private val segmentsAppended = atomic(0L)

    /** Segments the device has played past. Only the feeder advances it. */
    private val segmentsRetired = atomic(0L)

    // The last segment the callback resolved, which dates the anchor when a slot is being changed.
    // The callback writes these; the flush, run while both sides are quiescent, clears the flag.
    private val cacheBaseFrame = atomic(0L)
    private val cacheBasePtsUs = atomic(0L)
    private val cacheValid = atomic(false)
    private val segmentGiveupCount = atomic(0L)

    /** Walks that met a slot being changed and dated the anchor from the cache instead. */
    val segmentGiveups: Long get() = segmentGiveupCount.value

    // The callback's answer: the media time at the playhead boundary, and when that boundary is
    // reached. Written by the callback, read by the core.
    private val anchorSeq = atomic(0L)
    private val anchorPtsUs = atomic(0L)
    private val anchorNanos = atomic(0L)
    private val anchorValid = atomic(false)

    private val nanosPerFrame: Double = if (format.sampleRate > 0) 1_000_000_000.0 / format.sampleRate else 0.0

    override val underruns: Long get() = underrunCount.value

    override val limitedFrames: Long get() = limitedCount.value

    /** Frames written but not yet handed to the device. */
    override val bufferedFrames: Int get() = (written.value - consumed.value).toInt().coerceAtLeast(0)

    override val bufferedUs: Long get() = format.durationOf(bufferedFrames).micros

    /**
     * Frames the ring can still take.
     *
     * Not on [AudioRingHandle]: `AudioPlayback` never reads it, and the interface holds exactly what
     * `AudioPlayback` uses. It stays here because the ring's own tests and the differential oracle
     * compare it between the two implementations, and both of those hold the concrete types.
     */
    val freeFrames: Int get() = capacityFrames - bufferedFrames

    /**
     * Adds interleaved float samples.
     *
     * @param pts the media timestamp of the first frame in [source], when known.
     * @return frames accepted, which is fewer than [frames] when the ring is nearly full and zero in
     *         two cases: the ring is full, or [pts] needs a segment of its own and all four are still
     *         dating audio the device has not played. The feeder retries the remainder rather than
     *         dropping it, and the wait is the same one in both cases.
     */
    override fun write(source: FloatArray, sourceOffset: Int, frames: Int, pts: Pts?): Int {
        // Nothing to write means nothing is recorded either, and the order of these two lines is the
        // whole content of the rule. It reads like a triviality and it is not: the C ring's
        // `kprt_ring_begin_write` returns zero for a non-positive frame count before it looks at
        // anything else, so a zero-frame write there spends no timestamp segment. This ring used to
        // call `recordTimestamp` first, so four zero-frame writes with four discontinuous timestamps
        // spent all four segment slots and the fifth real write was refused. An independent
        // review measured both sides and found the difference; it is unreachable from
        // `AudioPlayback.submit`, which never asks for fewer than one frame, and it was a real
        // divergence in a contract the differential oracle claims to pin, so the two now agree and
        // the oracle has a row for it.
        if (frames <= 0) return 0
        val room = freeFrames
        if (room <= 0) return 0
        val toWrite = min(frames, room)

        val startFrame = written.value
        if (pts != null && !recordTimestamp(pts.micros, startFrame)) return 0

        var srcIndex = sourceOffset
        var frameIndex = (startFrame % capacityFrames).toInt()
        var remaining = toWrite
        while (remaining > 0) {
            val runFrames = min(remaining, capacityFrames - frameIndex)
            val destIndex = frameIndex * channels
            source.copyInto(
                destination = data,
                destinationOffset = destIndex,
                startIndex = srcIndex,
                endIndex = srcIndex + runFrames * channels,
            )
            // A NaN or infinite sample plays as silence, as in the C ring's commit (#1038).
            for (i in destIndex until destIndex + runFrames * channels) {
                if (!data[i].isFinite()) data[i] = 0f
            }
            srcIndex += runFrames * channels
            frameIndex = (frameIndex + runFrames) % capacityFrames
            remaining -= runFrames
        }

        written.value = startFrame + toWrite
        return toWrite
    }

    /**
     * Records where a media timestamp sits in the frame stream.
     *
     * A segment is opened only when the incoming timestamp disagrees with what continuity predicts,
     * which happens at the start, after a seek, and at a real gap in the audio. Opening one on every
     * buffer instead would make the clock follow the jitter in the container's timestamps.
     *
     * The feeder is the only writer of the segment ring, so reading the newest segment here needs no
     * retry loop. Continuity is predicted from that newest segment alone, because the frame this
     * timestamp lands on is never earlier than the one the newest segment starts at.
     *
     * @return false when a segment was needed and none could be freed. The caller writes nothing.
     */
    private fun recordTimestamp(ptsUs: Long, atFrame: Long): Boolean {
        val appended = segmentsAppended.value
        if (appended > segmentsRetired.value) {
            val newest = ((appended - 1) % MAX_SEGMENTS).toInt()
            // Through framesToMicros and not `delta * 1_000_000L / sampleRate`, which overflows.
            // The naive product overflows a signed 64 bit intermediate at a large frame delta, the
            // same defect once found in KiteFFmpeg's timestamp helpers.
            val micros = framesToMicros(atFrame - segmentStartFrame.loadAt(newest), format.sampleRate)
            if (driftWithinTolerance(segmentPtsUs.loadAt(newest), micros, ptsUs)) return true
        }
        return appendSegment(ptsUs, atFrame)
    }

    /**
     * [a] plus [b], saturating at the ends of the range rather than wrapping.
     *
     * Kotlin's `Long` addition wraps where C's is undefined, so this is not a crash on this side. It is
     * still the wrong number, and it dates every anchor the media clock is built from. The two rings
     * have to agree at every input, including the two the differential oracle now drives at the ends of
     * the range, and "both wrapped the same way" is agreement that proves nothing.
     * `add_saturating` in `kite_rt_render.c` is the same three lines.
     */
    private fun addSaturating(a: Long, b: Long): Long {
        val sum = a + b
        if (((a xor sum) and (b xor sum)) < 0) return if (b < 0) Long.MIN_VALUE else Long.MAX_VALUE
        return sum
    }

    /**
     * Is [ptsUs] where continuity from [basePtsUs] plus [micros] says it should be, within the
     * tolerance?
     *
     * A function rather than one expression because of the overflow. Kotlin's `Long` arithmetic wraps
     * where C's is undefined, so the naive form is not a crash here, but it is still wrong in the same
     * place and in a worse way for this library: a wrapped difference can land inside the tolerance,
     * and then the ring predicts the clock from a base an eternity away instead of opening a segment.
     * UBSan named the C side of exactly this during an independent review, and the two
     * implementations have to agree at every input or the differential oracle is comparing behaviours
     * rather than checking one.
     *
     * Any of the three overflows means the two timestamps are further apart than any tolerance, so the
     * answer is a discontinuity. [Long.MIN_VALUE] is its own case because `abs(Long.MIN_VALUE)` is
     * negative in Kotlin, which would read as a distance below every tolerance. `kite_rt_ring.c`'s
     * `drift_within_tolerance` is the same three decisions in the same order.
     */
    private fun driftWithinTolerance(basePtsUs: Long, micros: Long, ptsUs: Long): Boolean {
        val predicted = basePtsUs + micros
        // The sum overflowed when both addends have the sign the result does not.
        if (((basePtsUs xor predicted) and (micros xor predicted)) < 0) return false
        val drift = predicted - ptsUs
        // The difference overflowed when the operands differ in sign and the result takes the
        // subtrahend's.
        if (((predicted xor ptsUs) and (predicted xor drift)) < 0) return false
        if (drift == Long.MIN_VALUE) return false
        return abs(drift) < DISCONTINUITY_TOLERANCE_US
    }

    private fun appendSegment(ptsUs: Long, atFrame: Long): Boolean {
        if (segmentsAppended.value - segmentsRetired.value >= MAX_SEGMENTS) retireConsumedSegments()
        val appended = segmentsAppended.value
        if (appended - segmentsRetired.value >= MAX_SEGMENTS) return false

        val slot = (appended % MAX_SEGMENTS).toInt()
        beginSegmentWrite(slot)
        segmentStartFrame.storeAt(slot, atFrame)
        segmentPtsUs.storeAt(slot, ptsUs)
        endSegmentWrite(slot)
        segmentsAppended.value = appended + 1
        return true
    }

    /** Makes [slot]'s counter odd, so the callback does not use it until [endSegmentWrite]. Feeder only. */
    internal fun beginSegmentWrite(slot: Int) {
        val _ = segmentSlotSeq.incrementAndFetchAt(slot)
    }

    internal fun endSegmentWrite(slot: Int) {
        val _ = segmentSlotSeq.incrementAndFetchAt(slot)
    }

    /**
     * Drops segments the device has played past.
     *
     * A segment is finished once the callback has consumed every frame it dates, which is what the
     * next segment's start says. The segment holding the last consumed frame stays: that is the one
     * a callback still inside [render] is dating its anchor from, and the newest segment stays too,
     * because it dates everything still to be written.
     *
     * Called by the feeder only, when a new segment needs the slot, so the ring keeps its single
     * writer. A finished segment left in place until then costs nothing, since resolution always
     * takes the newest segment that covers the frame.
     */
    private fun retireConsumedSegments() {
        val consumedNow = consumed.value
        val appended = segmentsAppended.value
        val retired = segmentsRetired.value
        var stillNeeded = retired
        while (appended - stillNeeded > 1) {
            val nextStart = segmentStartFrame.loadAt(((stillNeeded + 1) % MAX_SEGMENTS).toInt())
            if (nextStart >= consumedNow) break
            stillNeeded++
        }
        if (stillNeeded == retired) return
        segmentsRetired.value = stillNeeded
    }

    override fun setGain(target: Float) {
        require(target.isFinite() && target >= 0f && target <= GAIN_MAX) {
            "gain must be between 0 and $GAIN_MAX, was $target"
        }
        gainTarget.value = target
    }

    override fun setCeiling(ceiling: Float) {
        require(ceiling.isFinite() && ceiling >= 1f && ceiling <= CEILING_MAX) {
            "a ceiling must be between 1 and $CEILING_MAX, was $ceiling"
        }
        limitCeiling.value = ceiling
    }

    override fun hold(held: Boolean) {
        // Not silent first, then the hold, in the order `kprt_ring_set_hold` takes. A render in
        // flight may still store a true it worked out under the old hold; it does that only with
        // the gain at zero, and being the latest render it leaves the gain there.
        silentNow.value = false
        holding.value = held
    }

    override val silent: Boolean get() = silentNow.value

    /**
     * Fills [destination] from the ring. Called on the device's real-time thread.
     *
     * Allocation free, lock free, and it never blocks. When the ring runs dry it writes silence for
     * the remainder and counts an underrun, because a device that is starved must still be fed
     * something: stopping would click.
     *
     * @param deadlineNanos when the last frame of the whole request becomes audible.
     * @return frames of real audio written. The rest of [destination] is silence.
     */
    fun render(destination: AudioSinkBuffer, frames: Int, deadlineNanos: Long): Int {
        val held = holding.value
        if (held) {
            // Nothing heard yet, so there is no level to walk down from.
            if (!gainStarted) {
                gainStarted = true
                gainCurrent = 0f
            }
            if (gainCurrent == 0f) {
                // Held at silence: exact zeroes, nothing consumed, no anchor and no underrun, so
                // the audio after the fade waits for the resume (#486).
                destination.writeSilence(frameOffset = 0, frames = frames)
                silentNow.value = true
                return frames
            }
        }
        val startFrame = consumed.value
        val writtenNow = written.value
        val available = (writtenNow - startFrame).toInt().coerceAtLeast(0)
        var toRead = min(frames, available)

        if (toRead > 0) {
            // Copy out first, then scale the copy. Two steps and not one, because `data` belongs to
            // the feeder: scaling in place would multiply frames it may still wrap into.
            var frameIndex = (startFrame % capacityFrames).toInt()
            var writtenSoFar = 0
            while (writtenSoFar < toRead) {
                val runFrames = min(toRead - writtenSoFar, capacityFrames - frameIndex)
                data.copyInto(
                    destination = renderScratch,
                    destinationOffset = writtenSoFar * channels,
                    startIndex = frameIndex * channels,
                    endIndex = (frameIndex + runFrames) * channels,
                )
                frameIndex = (frameIndex + runFrames) % capacityFrames
                writtenSoFar += runFrames
            }
            toRead = applyGain(renderScratch, toRead, held)
            // Before `consumed` moves, because the frames it reads must still be the feeder's to
            // leave alone.
            limit(renderScratch, startFrame, toRead, writtenNow, limitScale)
            destination.writeInterleaved(
                source = renderScratch,
                sourceOffset = 0,
                destinationFrameOffset = 0,
                frames = toRead,
            )
            consumed.value = startFrame + toRead
        }

        if (toRead < frames) {
            destination.writeSilence(frameOffset = toRead, frames = frames - toRead)
            // A held ring that stops short is silent from here on purpose, or ran dry partway down
            // the fade, and either way what follows is silence: the gain goes there too, so the
            // next render does not step back up to the level the walk had reached.
            if (held) {
                gainCurrent = 0f
            } else if (!ending.value) {
                underrunCount.incrementAndGet()
            }
        }

        if (toRead > 0) {
            // The request's last frame lands at deadlineNanos. Our last real frame is earlier than
            // that by however much of the request was silence.
            val boundaryNanos = deadlineNanos - ((frames - toRead) * nanosPerFrame).toLong()
            publishAnchor(lastRealFrame = startFrame + toRead - 1, atNanos = boundaryNanos)
        }

        // After the anchor, so a reader that sees silence also sees when the last faded frame
        // reaches the speaker. A held ring answers every frame, because its silence is deliberate
        // rather than a device going hungry, and a sink that reports a short render as an underrun
        // must not report a pause as one.
        silentNow.value = held && gainCurrent == 0f
        return if (held) frames else toRead
    }

    /**
     * Multiplies [frames] sample frames of interleaved [samples] in place, walking to the target.
     *
     * Only real frames are walked. Silence written after an underrun is already zero, and advancing
     * the ramp across it would make the gain depend on how badly the feeder was starved.
     *
     * The C ring does the same thing in the same order; the differential oracle compares the
     * samples, so a difference here is a failing row there rather than a surprise on one platform.
     *
     * @return the frames to consume: all of [frames], or under a [held] fade only those up to and
     *         including the one that reaches silence.
     */
    private fun applyGain(samples: FloatArray, frames: Int, held: Boolean): Int {
        // A hold walks to silence whatever the volume, and stops at the frame that reaches it. The
        // gain is above zero whenever this runs under a hold, so the walk below is the one that runs.
        val wanted = if (held) 0f else gainTarget.value
        if (!gainStarted) {
            gainStarted = true
            gainCurrent = wanted
        }
        var gain = gainCurrent
        // The loudest the frames still waiting can leave here unfolded. The walk moves between this
        // gain and the wanted one, and above unity the fold keeps every sample within full scale,
        // so only the part of that span at or below unity counts, and a boost that stays a boost
        // needs no limiting at all.
        limitScale = if (gain > 1f && wanted > 1f) 0f else min(if (gain > wanted) gain else wanted, 1f)
        if (gain == wanted) {
            if (wanted > 1f) {
                // Boosting. Fold, so a loud passage cannot leave here squared off.
                for (i in 0 until frames * channels) {
                    samples[i] *= wanted
                    samples[i] = softClip(samples[i], wanted)
                }
            } else if (wanted != 1f) {
                for (i in 0 until frames * channels) samples[i] *= wanted
            }
            return frames
        }
        var base = 0
        for (frame in 0 until frames) {
            gain = if (gain < wanted) min(wanted, gain + gainSlopePerFrame)
                   else max(wanted, gain - gainSlopePerFrame)
            // Per FRAME and not per buffer: a walk that crosses unity must leave the frames below
            // it exactly as they were and fold only the ones above.
            if (gain > 1f) {
                for (channel in 0 until channels) {
                    samples[base + channel] *= gain
                    samples[base + channel] = softClip(samples[base + channel], gain)
                }
            } else {
                for (channel in 0 until channels) samples[base + channel] *= gain
            }
            base += channels
            if (held && gain == 0f) {
                // The fade ends on this frame; the frames after it stay in the ring.
                gainCurrent = gain
                return frame + 1
            }
        }
        gainCurrent = gain
        return frames
    }

    /**
     * The peak limiter (#504): turns the gain down ahead of any frame that would pass full scale,
     * and leaves every other frame exactly as it was.
     *
     * [samples] holds [frames] frames already scaled by the volume, the first of them ring frame
     * [start]. The frames after them that the ring already holds are the lookahead, read raw from
     * [data] and scaled by [scale]; a frame the ring does not hold yet counts as needing nothing until
     * it arrives. The gain falls no faster than the box lets it and rises no faster than the
     * release. A frame the lookahead could not see coming, because it was not in the ring yet or the
     * volume rose after it was read, is turned down on the spot instead, and whatever rounding leaves
     * above full scale after the multiply is clamped, only on a frame being limited.
     *
     * Identical in order and arithmetic to `kprt_limit` in `kite_rt_render.c`, because the
     * differential oracle compares the samples.
     */
    private fun limit(samples: FloatArray, start: Long, frames: Int, writtenNow: Long, scale: Float) {
        val lookahead = limitLookahead
        var gain = limitGain
        var limited = 0L
        var base = 0
        // Levels are measured against the ceiling, so at 1 nothing moves by a bit.
        val ceiling = limitCeiling.value
        val inverse = 1f / ceiling

        if (limitReset.value) {
            limitReset.value = false
            limitEntered = start
            limitSum = lookahead.toDouble()
            limitReduced = 0
            limitOutSlot = 0
            limitInSlot = 0
            limitQueueHead = 0
            limitQueueCount = 0
            gain = 1f
        }
        var inPos = (limitEntered % capacityFrames).toInt()

        for (frame in 0 until frames) {
            val tail = start + frame + lookahead - 1

            // Bring the box's last frame in, and any before it that arrived late.
            while (limitEntered <= tail && limitEntered < writtenNow) {
                val entering = limitEntered
                val x = inPos * channels
                var level = 0f
                for (i in 0 until channels) {
                    val a = if (data[x + i] < 0f) -data[x + i] else data[x + i]
                    if (a > level) level = a
                }
                level = level * scale
                level = level * inverse
                while (limitQueueCount > 0 && limitQueueFrame[limitQueueHead] <= entering - lookahead) {
                    limitQueueHead = if (limitQueueHead + 1 == lookahead) 0 else limitQueueHead + 1
                    limitQueueCount--
                }
                if (level > 1f) {
                    val need = 1f / level
                    while (limitQueueCount > 0) {
                        var back = limitQueueHead + limitQueueCount - 1
                        if (back >= lookahead) back -= lookahead
                        if (limitQueueGain[back] < need) break
                        limitQueueCount--
                    }
                    var back = limitQueueHead + limitQueueCount
                    if (back >= lookahead) back -= lookahead
                    limitQueueGain[back] = need
                    limitQueueFrame[back] = entering
                    limitQueueCount++
                }
                val held = if (limitQueueCount > 0) limitQueueGain[limitQueueHead] else 1f
                limitHeld[limitInSlot] = held
                if (held < 1f) {
                    limitSum = limitSum + (held.toDouble() - 1.0)
                    limitReduced++
                }
                limitInSlot = if (limitInSlot + 1 == lookahead) 0 else limitInSlot + 1
                inPos = if (inPos + 1 == capacityFrames) 0 else inPos + 1
                limitEntered = entering + 1
            }

            val target: Float
            if (limitReduced == 0) {
                limitSum = lookahead.toDouble()
                target = 1f
            } else {
                target = (limitSum / lookahead.toDouble()).toFloat()
            }
            gain = gain + limitRelease
            if (gain > target) gain = target
            if (gain > 1f) gain = 1f
            var peak = 0f
            for (i in 0 until channels) {
                val y = samples[base + i]
                val a = if (y < 0f) -y else y
                if (a > peak) peak = a
            }
            peak = peak * inverse
            if (peak * gain > 1f) gain = 1f / peak
            if (gain < 1f) {
                for (i in 0 until channels) {
                    var y = samples[base + i] * gain
                    if (y > ceiling) y = ceiling else if (y < -ceiling) y = -ceiling
                    samples[base + i] = y
                }
                limited++
            }
            base += channels

            // The frame leaves the box, and the frame after the box's end, not in it yet, counts as 1.
            val leaving = limitHeld[limitOutSlot]
            if (leaving < 1f) {
                limitSum = limitSum + (1.0 - leaving.toDouble())
                limitReduced--
            }
            limitOutSlot = if (limitOutSlot + 1 == lookahead) 0 else limitOutSlot + 1
        }
        limitGain = gain
        if (limited > 0) limitedCount.value = limitedCount.value + limited
    }

    /**
     * Publishes the media time one sample past [lastRealFrame], reached at [atNanos].
     *
     * Runs on the real-time thread, so it allocates nothing and returns nothing: the segment it needs
     * is found by reading the preallocated ring into local values under the feeder's sequence
     * counter, and the answer goes straight into the anchor's own fields.
     *
     * A frame earlier than the oldest live segment is dated by continuity from that segment, which is
     * what the frames written before the first timestamp arrived need. When no segment exists at all
     * nothing is published, and the clock keeps reading null, which is the honest answer.
     */
    private fun publishAnchor(lastRealFrame: Long, atNanos: Long) {
        val appended = segmentsAppended.value
        val retired = segmentsRetired.value
        var baseFrame = 0L
        var basePtsUs = 0L
        var found = false
        var torn = false
        // Newest first, each slot tried once: the walk never waits for the feeder.
        var index = appended - 1
        while (index >= retired) {
            val slot = (index % MAX_SEGMENTS).toInt()
            val opening = segmentSlotSeq.loadAt(slot)
            if (opening % 2L != 0L) {
                torn = true
                break
            }
            val frame = segmentStartFrame.loadAt(slot)
            val pts = segmentPtsUs.loadAt(slot)
            if (segmentSlotSeq.loadAt(slot) != opening) {
                torn = true
                break
            }
            // The oldest live segment dates earlier frames by continuity, so it is used even when
            // it starts after this frame.
            if (index > retired && frame > lastRealFrame) {
                index--
                continue
            }
            baseFrame = frame
            basePtsUs = pts
            found = true
            break
        }
        if (found) {
            cacheBaseFrame.value = baseFrame
            cacheBasePtsUs.value = basePtsUs
            cacheValid.value = true
        } else {
            // No segment at all is the honest "nothing dated yet", not a give-up.
            if (torn) segmentGiveupCount.value = segmentGiveupCount.value + 1
            if (!cacheValid.value) return
            baseFrame = cacheBaseFrame.value
            basePtsUs = cacheBasePtsUs.value
        }

        // The same overflow again, and this is the site that matters most: it dates every
        // anchor the audio clock is built from.
        val boundaryPtsUs =
            addSaturating(basePtsUs, framesToMicros(lastRealFrame + 1 - baseFrame, format.sampleRate))
        anchorSeq.incrementAndGet()
        anchorPtsUs.value = boundaryPtsUs
        anchorNanos.value = atNanos
        anchorValid.value = true
        anchorSeq.incrementAndGet()
    }

    /**
     * How far the media has been played, and the instant it reaches that point.
     *
     * Read by the core to anchor the audio clock. Null before the device has played anything, and
     * after a flush.
     *
     * The anchor the callback last published. Bounded as kprt_ring_anchor is: at most
     * [ANCHOR_READ_ATTEMPTS] tries, then the last good reading, counted in [anchorGiveups]. An
     * unbounded spin held the caller, and every thread waiting on its lock, for as long as the
     * device thread was preempted between its two sequence stores (#827).
     */
    override fun anchor(): AudioAnchor? {
        repeat(ANCHOR_READ_ATTEMPTS) {
            val seq = anchorSeq.value
            if (seq % 2L != 0L) return@repeat
            val valid = anchorValid.value
            val pts = anchorPtsUs.value
            val nanos = anchorNanos.value
            if (anchorSeq.value != seq) return@repeat
            readerValid.value = valid
            readerPtsUs.value = pts
            readerNanos.value = nanos
            return if (valid) AudioAnchor(Pts(pts), nanos) else null
        }
        anchorGiveupCount.incrementAndGet()
        return if (readerValid.value) AudioAnchor(Pts(readerPtsUs.value), readerNanos.value) else null
    }

    // The last anchor read whole, which a read that runs out of attempts answers with.
    private val readerValid = atomic(false)
    private val readerPtsUs = atomic(0L)
    private val readerNanos = atomic(0L)
    private val anchorGiveupCount = atomic(0L)

    /** Anchor reads that ran out of attempts and answered with the last good reading. */
    val anchorGiveups: Long get() = anchorGiveupCount.value

    /**
     * Holds the anchor's counter odd, the state a device thread preempted between its two stores
     * leaves, until [endAnchorWriteForTest]. Tests only.
     */
    internal fun beginAnchorWriteForTest() {
        anchorSeq.incrementAndGet()
    }

    internal fun endAnchorWriteForTest() {
        anchorSeq.incrementAndGet()
    }

    /** Tells the ring that the feeder has finished, so trailing silence is not an underrun. */
    override fun markEnding() {
        ending.value = true
    }

    /**
     * Discards everything unplayed.
     *
     * Precondition, and not advice: the sink is stopped and both sides are quiescent, meaning the
     * device callback is provably out of [render] and the feeder is not inside [write]. This is
     * required because [flush] writes [consumed], which is the callback's own counter, and drops the
     * segments the callback dates its anchor from. A device still pulling from a ring being cleared
     * would play a mixture of the old position and the new one, and would date it from either.
     *
     * The seek sequence stops the sink and waits for the feeder to acknowledge quiescence before
     * calling this, for exactly that reason.
     */
    override fun flush() {
        ending.value = false
        anchorValid.value = false
        // Left valid, the cache would date fresh samples from the abandoned position.
        cacheValid.value = false
        segmentsRetired.value = 0
        segmentsAppended.value = 0
        consumed.value = written.value
        // The frames the limiter read ahead are gone, so its next render starts it over.
        limitReset.value = true
    }

    internal companion object {
        /** How far a timestamp may drift from continuity before a segment of its own is opened. */
        const val DISCONTINUITY_TOLERANCE_US: Long = 1_000

        /**
         * Timestamp segments held at once.
         *
         * Four covers what can be in flight: the segment the device is playing, the one it is about
         * to reach, and a discontinuity written on top of both. A file that needs more than that
         * between two device callbacks is not a file anyone can play.
         */
        const val MAX_SEGMENTS: Int = 4

        /** The anchor read's budget, KPRT_ANCHOR_READ_ATTEMPTS of the C ring. */
        const val ANCHOR_READ_ATTEMPTS: Int = 64

        /**
         * The saturator the gain walk folds through above unity.
         *
         * Identity up to the knee, then a rational fold that approaches full scale without ever
         * reaching it: the excess over the knee is mapped through x/(1+x), which is 0 at the knee
         * and tends to 1 however hard it is driven. So a boosted passage compresses instead of
         * squaring off, and a boost can never produce a sample outside full scale.
         *
         * Written as separate statements ON PURPOSE, matching `kprt_soft_clip` in
         * `kite_rt_render.c` statement for statement. The C side compiles with -ffp-contract=off so
         * its multiply-add cannot become an FMA; this side must not be written in a shape that
         * invites the same fusion, because the differential oracle compares the two rings by raw
         * bits and one fused instruction is a failing row rather than a rounding difference.
         */
        internal fun softClip(x: Float, gain: Float): Float {
            // The knee follows the gain (#822): with a fixed knee at 0.75, a volume of 1.0001 bent
            // every sample above it as hard as a large boost and turned a full-scale peak down to
            // 0.875. Now a sample whose boosted level stays below full scale passes untouched, the
            // fold runs from the knee to the boosted full scale, and a full-scale input always
            // plays at full scale, so no peak gets quieter as the volume rises.
            val inverse = 1f / gain
            val knee = if (inverse > 0.75f) inverse else 0.75f
            val mag = if (x < 0f) -x else x
            if (mag <= knee) return x
            var excess = (mag - knee) / (gain - knee)
            if (excess > 1f) excess = 1f
            var folded = excess + excess
            folded = folded / (1f + excess)
            folded = (1f - knee) * folded
            folded = knee + folded
            return if (x < 0f) -folded else folded
        }
    }
}
