package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MeasuredLoudness
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/** The loudness of a mean square after the K filter, in LUFS. */
internal fun lufsOf(power: Double): Double = if (power > 0.0) -0.691 + 10 * log10(power) else Double.NEGATIVE_INFINITY

/** Below this a block is silence, by BS.1770, as a mean square. */
internal val SILENCE_POWER: Double = 10.0.pow((-70 + 0.691) / 10)

/**
 * The power of a sound as BS.1770 hears it: every 100 ms the mean square of the last 400 ms, after the K filter, with
 * the channels weighted (#1679). [onBlock] gets each one.
 */
internal class LoudnessBlocks(private val format: AudioFormat, private val onBlock: (Double) -> Unit) {
    private val weights = channelWeights(format)
    private val filters = Array(format.channels) { KFilter(format.sampleRate) }
    private val stepFrames = maxOf(1, format.sampleRate / 10)
    private val steps = DoubleArray(4)
    private var stepCount = 0L
    private var inStep = 0
    private var sum = 0.0

    /** The highest sample so far. */
    var peak: Float = 0f

    fun matches(other: AudioFormat): Boolean = format == other

    fun feed(interleaved: FloatArray, frames: Int) {
        val channels = format.channels
        var at = 0
        while (at < frames) {
            val count = minOf(frames - at, stepFrames - inStep)
            for (channel in 0 until channels) {
                val filter = filters[channel]
                var power = 0.0
                var index = at * channels + channel
                repeat(count) {
                    // One sample that is not a number would stay in the filter for ever.
                    val sample = interleaved[index].let { if (it.isFinite()) it else 0f }
                    val size = abs(sample)
                    if (size > peak) peak = size
                    val heard = filter.next(sample.toDouble())
                    power += heard * heard
                    index += channels
                }
                filter.settle()
                sum += power * weights[channel]
            }
            at += count
            inStep += count
            if (inStep == stepFrames) {
                steps[(stepCount++ % 4).toInt()] = sum / stepFrames
                sum = 0.0
                inStep = 0
                if (stepCount >= 4) onBlock(steps.sum() / 4)
            }
        }
    }
}

/** The loudness of a whole programme, with the two gates of BS.1770, in a fixed amount of memory. */
internal class LoudnessMeter {
    /** The blocks by loudness, a tenth of a LU each, from -70 LUFS up. */
    private val counts = LongArray(BINS)
    private val powers = DoubleArray(BINS)
    private val parts = ArrayList<LoudnessBlocks>()

    fun feed(interleaved: FloatArray, frames: Int, format: AudioFormat) {
        val part = parts.lastOrNull()?.takeIf { it.matches(format) } ?: LoudnessBlocks(format, ::add).also { parts += it }
        part.feed(interleaved, frames)
    }

    private fun add(power: Double) {
        if (power <= SILENCE_POWER) return
        val bin = binOf(power)
        counts[bin]++
        powers[bin] += power
    }

    private fun binOf(power: Double): Int = ((lufsOf(power) + 70) * 10).toInt().coerceIn(0, BINS - 1)

    /** What was measured, or null when nothing but silence was heard. */
    fun result(): MeasuredLoudness? {
        val all = counts.sum()
        if (all == 0L) return null
        // A tenth of the mean of all blocks is 10 LU below it.
        val from = binOf(maxOf(SILENCE_POWER, powers.sum() / all / 10))
        var count = 0L
        var power = 0.0
        for (bin in from until BINS) {
            count += counts[bin]
            power += powers[bin]
        }
        if (count == 0L) return null
        return MeasuredLoudness(lufsOf(power / count).toFloat(), parts.maxOf { it.peak })
    }

    private companion object {
        const val BINS = 1000
    }
}

/**
 * Brings a sound that nobody measured to a loudness while it plays, with a gain that moves too slowly to be heard
 * (#1679). It averages up to [MEMORY_BLOCKS] of what it heard, with silences and quiet passages left out as the meter
 * does. The feeder feeds it and reads the gain; one feeder at a time.
 *
 * @param sound what is levelled. The same sound, or the next song of the same album, keeps the average.
 * @param startDb where the gain starts, which is what the sound before it needed when that turned it down.
 */
internal class LevelRider(val sound: Any, startDb: Double = 0.0) {
    /** The loudness to reach, in LUFS. */
    @kotlin.concurrent.Volatile
    var targetLufs: Double = 0.0

    @kotlin.concurrent.Volatile
    var gainDb: Double = startDb
        private set

    private var blocks: LoudnessBlocks? = null
    private var heard = 0L
    private var heardPower = 0.0
    private var counted = 0L
    private var countedPower = 0.0
    private var peak = 0f

    /** The gain now, as a factor. */
    val gain: Float get() = gainDb.let { if (it == 0.0) 1f else 10.0.pow(it / 20).toFloat() }

    fun feed(interleaved: FloatArray, frames: Int, format: AudioFormat) {
        val part = blocks?.takeIf { it.matches(format) } ?: LoudnessBlocks(format, ::hear).also { blocks = it }
        part.feed(interleaved, frames)
    }

    private fun hear(power: Double) {
        val part = blocks
        if (part != null) {
            // A loud moment holds a boost back for a while, not for the rest of a stream of hours.
            peak = maxOf(peak * PEAK_FALL, part.peak)
            part.peak = 0f
        }
        if (power <= SILENCE_POWER) return
        heard++
        heardPower += (power - heardPower) / minOf(heard, MEMORY_BLOCKS)
        if (power >= heardPower / 10) {
            counted++
            countedPower += (power - countedPower) / minOf(counted, MEMORY_BLOCKS)
        }
        if (counted == 0L) return
        val room = if (peak > 0f) -20 * log10(peak.toDouble()) else 0.0
        val wanted = (targetLufs - lufsOf(countedPower)).coerceIn(-MOST_DB, minOf(MOST_BOOST_DB, maxOf(0.0, room)))
        val down = if (heard <= START_BLOCKS) START_DOWN_DB else DOWN_DB
        gainDb += (wanted - gainDb).coerceIn(-down, UP_DB)
    }

    internal companion object {
        /** Three minutes of blocks of 100 ms. */
        const val MEMORY_BLOCKS = 1_800L

        /** How far the gain moves in 100 ms: slower up than down, and faster down in the first ten seconds. */
        const val UP_DB = 0.03
        const val DOWN_DB = 0.05
        const val START_DOWN_DB = 0.15
        const val START_BLOCKS = 100L

        const val MOST_BOOST_DB = 12.0
        const val MOST_DB = 40.0

        /** Half in about 35 seconds. */
        const val PEAK_FALL = 0.998f
    }
}

/** How much each channel counts: the surrounds 1.5 dB more and the bass channel not at all. */
private fun channelWeights(format: AudioFormat): DoubleArray {
    val even = DoubleArray(format.channels) { 1.0 }
    val mask = format.channelLayoutMask ?: when (format.channels) {
        6 -> 0x60fL
        8 -> 0x63fL
        else -> return even
    }
    if (mask <= 0 || mask.countOneBits() != format.channels) return even
    var channel = 0
    for (bit in 0..62) {
        if (mask and (1L shl bit) == 0L) continue
        even[channel++] = when (bit) {
            3 -> 0.0
            9, 10 -> 1.41
            // The back pair is the surround pair where no side pair is.
            4, 5 -> if (mask and 0x600L == 0L) 1.41 else 1.0
            else -> 1.0
        }
    }
    return even
}

/** The two filters of BS.1770, a high shelf and a high pass, for any sample rate. */
private class KFilter(sampleRate: Int) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private val c1: Double
    private val c2: Double
    private var s1 = 0.0
    private var s2 = 0.0
    private var h1 = 0.0
    private var h2 = 0.0

    init {
        // The analog filters behind the coefficients that the standard states for 48 kHz.
        val k = tan(PI * minOf(1681.974450955533 / sampleRate, 0.49))
        val high = 10.0.pow(3.999843853973347 / 20)
        val band = high.pow(0.4996667741545416)
        val q = 0.7071752369554196
        val a0 = 1 + k / q + k * k
        b0 = (high + band * k / q + k * k) / a0
        b1 = 2 * (k * k - high) / a0
        b2 = (high - band * k / q + k * k) / a0
        a1 = 2 * (k * k - 1) / a0
        a2 = (1 - k / q + k * k) / a0
        val low = tan(PI * 38.13547087602444 / sampleRate)
        val lowQ = 0.5003270373238773
        val low0 = 1 + low / lowQ + low * low
        c1 = 2 * (low * low - 1) / low0
        c2 = (1 - low / lowQ + low * low) / low0
    }

    fun next(x: Double): Double {
        val y = b0 * x + s1
        s1 = b1 * x - a1 * y + s2
        s2 = b2 * x - a2 * y
        val z = y + h1
        h1 = -2 * y - c1 * z + h2
        h2 = y - c2 * z
        return z
    }

    /** Drops what is left of a sound that ended, which is slow to calculate with once it is very small. */
    fun settle() {
        if (abs(s1) < TINY && abs(s2) < TINY) { s1 = 0.0; s2 = 0.0 }
        if (abs(h1) < TINY && abs(h2) < TINY) { h1 = 0.0; h2 = 0.0 }
    }

    private companion object {
        const val TINY = 1e-30
    }
}
