package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEffect
import io.github.yuroyami.kiteplayer.AudioEffectBlock
import io.github.yuroyami.kiteplayer.AudioEffectPlace
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlin.coroutines.cancellation.CancellationException

/** An effect that the app attached, and where. */
internal class AttachedEffect(val effect: AudioEffect, val place: AudioEffectPlace)

/**
 * The app's own effects at one place of the pipeline, in the order they were attached (#1673).
 *
 * Every frame that goes in comes out once and in order: an effect may hold frames, and never changes how many there
 * are. The frame count of the output is therefore the frame count of the input, and the clock needs no more than the
 * number that is held, [held]. Owned by the feeder, as the pipeline is.
 */
internal class EffectChain(
    private val format: AudioFormat,
    private val onFailed: (AttachedEffect, Throwable) -> Unit,
) {
    private var stages: List<EffectStage> = emptyList()

    /** The last [process]'s answer. The input itself when no effect stands here. */
    var output: FloatArray = FloatArray(0)
        private set

    val isEmpty: Boolean get() = stages.isEmpty()

    /** The frames that went in and are still to come out. */
    val held: Int get() = stages.sumOf { it.held }

    /** Makes [wanted] the effects here. One that left finishes with the next block. */
    fun set(wanted: List<AttachedEffect>) {
        val kept = stages.onEach { stage -> if (wanted.none { it === stage.attached }) stage.leaves = true }
        val fresh = wanted.filter { one -> kept.none { it.attached === one } }
        if (fresh.isNotEmpty()) stages = kept + fresh.map { EffectStage(it, format, onFailed) }
    }

    /** Whether [effect] was taken out here and its end is still to come. */
    fun stillEnds(effect: AudioEffect): Boolean = stages.any { it.leaves && !it.isOut && it.attached.effect === effect }

    /**
     * Runs [frames] frames of [input] through every effect. [timeAt] answers the media time of the frame that lies
     * the given number of frames before the first of [input]. With [ending] each effect hands on all it holds.
     */
    fun process(input: FloatArray, frames: Int, ending: Boolean, timeAt: (Int) -> Long?): Int {
        var now = input
        var count = frames
        var behind = 0
        for (stage in stages) {
            val before = stage.held
            val made = stage.process(now, count, ending, if (count > 0) timeAt(behind) else null)
            now = stage.output
            count = made
            behind += before
        }
        if (stages.any { it.isOut }) stages = stages.filterNot { it.isOut }
        output = now
        return count
    }

    /** The sound goes on from another place, so what the effects hold is worth nothing. */
    fun reset() {
        stages.forEach { it.reset() }
        stages = stages.filterNot { it.leaves }
    }
}

/** One effect with the frames it still owes. */
private class EffectStage(
    val attached: AttachedEffect,
    format: AudioFormat,
    private val onFailed: (AttachedEffect, Throwable) -> Unit,
) {
    private val format = format.copy(sampleFormat = io.github.yuroyami.kiteplayer.spi.SampleFormat.F32)
    private val channels = format.channels
    private val mostHeld = format.sampleRate.toLong() * MOST_HELD_SECONDS
    private val block = AudioEffectBlock()
    private var started = false

    /** The frames of the effect's own that are still to be left out, from [AudioEffect.delayFrames]. */
    private var ahead = 0

    // The frames that went in and did not come out, unchanged: what plays if the effect fails.
    private var owed = FloatArray(0)
    private var owedStart = 0

    var held = 0
        private set

    /** The app took the effect out, so the next block ends it. */
    var leaves = false

    /** Nothing passes this stage any more. */
    var isOut = false
        private set

    var output = FloatArray(0)
        private set
    private var made = 0

    fun process(input: FloatArray, frames: Int, ending: Boolean, timeMicros: Long?): Int {
        made = 0
        if (leaves) {
            finish()
            isOut = true
            append(input, 0, frames)
            return made
        }
        owe(input, frames)
        guarded {
            if (frames > 0) {
                if (!started) {
                    attached.effect.start(format)
                    ahead = attached.effect.delayFrames
                    check(ahead in 0..mostHeld) { "the effect named a delay of $ahead frames" }
                    started = true
                }
                block.fill(input, frames, format, timeMicros)
                attached.effect.process(block)
                val skipped = minOf(ahead, block.frames)
                ahead -= skipped
                val given = block.frames - skipped
                check(given <= held) { "the effect gave back $given frames and had $held to give" }
                check(held - given + ahead <= mostHeld) { "the effect held more than $MOST_HELD_SECONDS seconds of sound" }
                take(skipped, given)
            }
        }
        if (ending && !isOut) finish()
        return made
    }

    /** Lets the effect give the rest. What it does not give plays unchanged. */
    private fun finish() {
        if (started) {
            guarded {
                block.fill(block.samples, 0, format, null)
                attached.effect.finish(block)
                val skipped = minOf(ahead, block.frames)
                take(skipped, minOf(block.frames - skipped, held))
            }
        }
        payOwed()
        started = false
        ahead = 0
    }

    fun reset() {
        started = false
        ahead = 0
        held = 0
        owedStart = 0
    }

    private inline fun guarded(run: () -> Unit) {
        try {
            run()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            payOwed()
            isOut = true
            onFailed(attached, failure)
        }
    }

    /** Plays [frames] frames of the block from [from] on. A sample that is no number is silent, as at the pipeline's start. */
    private fun take(from: Int, frames: Int) {
        val at = made * channels
        append(block.samples, from, frames)
        for (i in at until made * channels) if (!output[i].isFinite()) output[i] = 0f
        held -= frames
        owedStart = if (held == 0) 0 else owedStart + frames
    }

    private fun payOwed() {
        append(owed, owedStart, held)
        held = 0
        owedStart = 0
    }

    private fun owe(input: FloatArray, frames: Int) {
        val end = (owedStart + held + frames) * channels
        if (end > owed.size) {
            val room = if ((held + frames) * channels * 2 <= owed.size) owed else FloatArray((held + frames) * channels * 2)
            owed.copyInto(room, 0, owedStart * channels, (owedStart + held) * channels)
            owed = room
            owedStart = 0
        }
        input.copyInto(owed, (owedStart + held) * channels, 0, frames * channels)
        held += frames
    }

    private fun append(source: FloatArray, from: Int, frames: Int) {
        val size = (made + frames) * channels
        if (output.size < size) output = output.copyOf(size)
        source.copyInto(output, made * channels, from * channels, (from + frames) * channels)
        made += frames
    }

    private companion object {
        const val MOST_HELD_SECONDS = 10
    }
}

/** Where each frame that an [EffectChain] still holds came from, so its output is dated when it comes out (#1673). */
internal class HeldRuns {
    private class Run(val start: Long, val source: Double, val slope: Double, val rate: Double)

    private val lines = ArrayDeque<Run>()
    private var received = 0L
    private var emitted = 0L

    /** The runs of the last [emit]. */
    val runs: OutputRuns = OutputRuns()

    fun receive(from: OutputRuns, frames: Int) {
        for (index in 0 until from.count) {
            val start = received + from.start(index)
            if (lines.lastOrNull()?.start == start) lines.removeLast()
            lines.addLast(Run(start, from.source(index), from.slope(index), from.rate(index)))
        }
        received += frames
    }

    fun emit(frames: Int) {
        runs.clear()
        val end = emitted + frames
        while (lines.size > 1 && lines[1].start <= emitted) lines.removeFirst()
        for (line in lines) {
            if (line.start >= end) break
            val start = maxOf(line.start, emitted)
            runs.add((start - emitted).toInt(), line.source + (start - line.start) * line.slope, line.slope, line.rate)
        }
        emitted = end
    }

    fun reset() {
        lines.clear()
        runs.clear()
        received = 0
        emitted = 0
    }
}
