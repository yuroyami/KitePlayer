@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.DownmixConfig
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.microseconds
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * A crossfade from the current item into the next (#434): the next item's share, which the
 * current item's feeder mixes into its own sound before the ring. See `docs/gapless-queue.md`.
 *
 * The actor arms it once the next item is primed, and the feeder mixes. [incoming] and the
 * buffer it is mixed from are shared under [lock]: the actor takes the share back under it when
 * the preload is dropped, without parking the feeder, because a park abandons the sound the
 * feeder is writing, and this item goes on playing.
 */
internal class Crossfade(
    /** The epoch the fade was armed in. A seek moves on from it, and the feeder leaves the fade. */
    val epoch: Generation,
    /** Where the fade starts, in microseconds of the current item's file. */
    val startUs: Long,
    /** Where it ends: the current item's end. */
    val endUs: Long,
    /**
     * The next item's ReplayGain over the current one's. The current item's trim scales the
     * whole mix, so the next item's share comes out at its own gain.
     */
    val gainRatio: Float,
    incoming: OpenSession,
) {
    val lock = SynchronizedObject()

    /** The next item, or null once its share was taken back and only the fade-out goes on. */
    var incoming: OpenSession? = incoming

    /** The fade's length in frames, set at its first frame, or zero before. The feeder's. */
    var frames: Long = 0

    /** How many of [frames] were written. The feeder's. */
    var done: Long = 0

    /**
     * The next item's sound that is ready to be mixed, in the current item's format: [ready] frames of
     * [samples], of which [used] are mixed.
     */
    var samples: FloatArray = FloatArray(0)
    var ready: Int = 0
    var used: Int = 0

    /** Makes the next item's sound fit the current item's (#1878). Null until its first buffer. */
    var converter: FadeConverter? = null

    /** Every frame of the next item's own sound that went into [converter]. */
    var fed: Long = 0

    /** Every frame of the next item's share that the mix took, before and in [samples]. */
    var taken: Long = 0

    /**
     * The next item's buffers that are not heard to their end yet, oldest first. The rate conversion
     * runs a few frames ahead of what it gave, so the one it reads from is not always the last.
     */
    val held = ArrayDeque<HeldShare>()

    val interleaver = Interleaver()

    /** The frame of the next item's own sound that follows the last one mixed, counted from its first. */
    private fun sourceAt(): Long {
        val format = converter ?: return 0L
        return taken * format.source.sampleRate / format.target.sampleRate
    }

    /** Adds [frames] frames of [converted], in the current item's format, to what is ready. Under [lock]. */
    fun add(converted: FloatArray, frames: Int, channels: Int) {
        val left = ready - used
        val needed = (left + frames) * channels
        val into = if (samples.size < needed) FloatArray(needed * 2) else samples
        samples.copyInto(into, 0, used * channels, ready * channels)
        converted.copyInto(into, left * channels, 0, frames * channels)
        samples = into
        used = 0
        ready = left + frames
    }

    /** Closes the buffers that were heard to their end. Under [lock]. */
    fun releaseHeard() {
        val at = sourceAt()
        while (held.isNotEmpty() && held.first().let { it.start + it.buffer.frameCount <= at }) close(held.removeFirst().buffer)
    }

    /** How many frames of the oldest buffer in [held] were heard. Under [lock]. */
    fun heardOfOldest(): Int = held.firstOrNull()?.let { (sourceAt() - it.start).coerceAtLeast(0L).toInt() } ?: 0

    /** Closes every buffer of the next item, which its lanes count as theirs. Under [lock]. */
    fun dropBuffers() {
        while (held.isNotEmpty()) close(held.removeFirst().buffer)
        ready = 0
        used = 0
    }

    private fun close(buffer: AudioBuffer) {
        buffer.close()
        incoming?.audioInFlight?.decrementAndGet()
    }
}

/** A buffer of a crossfade's next item, and the frame of the item's share that it starts at. */
internal class HeldShare(val buffer: AudioBuffer, val start: Long)

/**
 * Turns the sound of a crossfade's next item into the format of the current item, for the time of the
 * fade (#1878). Two items of one format pass through as they are. The feeder's.
 */
internal class FadeConverter(
    val source: AudioFormat,
    val target: AudioFormat,
    downmix: DownmixConfig,
    /** The channels of the output that plays the mix. */
    outputChannels: Int,
) {
    private val same = source.sampleRate == target.sampleRate && source.channels == target.channels

    /** One channel goes to the front pair of a surround sound, as it does on its own in two speakers. */
    private val frontPair = source.channels == 1 && target.channels > 2

    /**
     * In an output of several speakers, a sound folded into one channel keeps its level: what is in both
     * speakers would come out 3 dB louder in the fade than after it.
     */
    private val foldGain = if (target.channels == 1 && source.channels > 1 && outputChannels > 1) sqrt(0.5f) else 1f
    private val mixer = when {
        same || source.channels == target.channels && ChannelMixer(source, target, policy = downmix).isIdentity -> null
        frontPair -> null
        else -> ChannelMixer(source, target, policy = downmix)
    }
    private val resampler =
        if (source.sampleRate == target.sampleRate) null else SincResampler(source.sampleRate, target.sampleRate, target.channels)

    /** What the last [convert] wrote. */
    var output: FloatArray = FloatArray(0)
        private set

    /** Converts [frames] frames of [input], which starts [skip] frames in, into [output], and says how many it made. */
    fun convert(input: FloatArray, skip: Int, frames: Int): Int {
        val from = if (skip == 0) input else input.copyOfRange(skip * source.channels, (skip + frames) * source.channels)
        val mixed = when {
            frontPair -> FloatArray(frames * target.channels).also { out ->
                for (i in 0 until frames) {
                    out[i * target.channels] = from[i]
                    out[i * target.channels + 1] = from[i]
                }
            }
            mixer != null -> FloatArray(frames * target.channels).also { out ->
                mixer.mix(from, out, frames)
                if (foldGain != 1f) for (i in 0 until frames) out[i] *= foldGain
            }
            else -> from
        }
        if (resampler == null) {
            output = mixed
            return frames
        }
        val room = resampler.outputCapacity(frames) * target.channels
        if (output.size < room) output = FloatArray(room)
        return resampler.process(mixed, frames, output)
    }
}

/**
 * Where the next item's feeder picks up after a crossfade gave it the ring (#434): the buffers
 * the fade was mixing from, with the frames of the first already heard, and the rest of the fade-in
 * when the current item ended before the fade did.
 */
internal class FadeInRest(
    val buffers: List<AudioBuffer>,
    val skipFrames: Int,
    val done: Long,
    val frames: Long,
)

/**
 * The next queue item at [index], [item], which joins the current one on its reads (#456), and
 * [chainEndUs], where the run of parts of the file that follow one another in the play order
 * ends, which is where the reads go on to.
 */
internal class Join(val index: Int, val item: MediaItem, val chainEndUs: Long)

/**
 * Where one turn of an A-B loop stops (#467). The actor gives it at the start of the turn. The
 * feeder stops at it only while nothing it wrote in this epoch reaches past [us], so the ring
 * never holds a sample from past B ahead of the next pass: an end given too late is passed by,
 * and the B crossing goes back by the seek. Stopped at, the feeder writes up to [us] exactly,
 * keeps the rest of that buffer, and holds it, unwritten, until the next pass takes the ring or
 * the end is lifted, when it carries on from [us] with nothing lost. A new end is a new object,
 * so the feeder tells a lifted end from one given again for the same B.
 *
 * With [stops], nothing follows: playback pauses at a marker there (#1814), so the feeder also empties the
 * conversion stages and lets the last moment of the sound fade out.
 */
internal class PassEnd(val us: Long, val stops: Boolean = false) {
    /** True once every sample before [us] is written and the feeder holds the rest. */
    val reached = atomic(false)
}
