@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.audio

import io.github.yuroyami.kiteplayer.internal.MixLayout
import kotlin.jvm.JvmSynthetic
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan
import kotlin.native.HiddenFromObjC

/** What a measurement found. [integratedLufs] is negative infinity when nothing was loud enough to count. */
public class LoudnessResult(
    public val integratedLufs: Double,
    /** The largest sample magnitude seen, where 1 is full scale. May exceed 1 for material that clips. */
    public val samplePeak: Float,
    /** Blocks that survived both gates. Zero means the answer is negative infinity. */
    public val blocksMeasured: Int,
    /**
     * The true peak of ITU-R BS.1770-4 Annex 2, where 1 is full scale: the largest magnitude of the
     * signal four times oversampled, so a peak that falls between two samples counts (#828). Never
     * below [samplePeak]. This is the peak ReplayGain 2.0 and EBU R128 ask for; a gain limited by the
     * sample peak alone can still clip.
     */
    public val truePeak: Float = samplePeak,
) {
    /** The result as it was before the true peak, which then reads as the sample peak. */
    public constructor(integratedLufs: Double, samplePeak: Float, blocksMeasured: Int) :
        this(integratedLufs, samplePeak, blocksMeasured, samplePeak)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LoudnessResult) return false
        return integratedLufs.compareTo(other.integratedLufs) == 0 &&
            samplePeak.compareTo(other.samplePeak) == 0 &&
            blocksMeasured == other.blocksMeasured &&
            truePeak.compareTo(other.truePeak) == 0
    }

    override fun hashCode(): Int {
        var result = integratedLufs.hashCode()
        result = 31 * result + samplePeak.hashCode()
        result = 31 * result + blocksMeasured.hashCode()
        result = 31 * result + truePeak.hashCode()
        return result
    }

    override fun toString(): String =
        "LoudnessResult(integratedLufs=$integratedLufs, samplePeak=$samplePeak, " +
            "blocksMeasured=$blocksMeasured, truePeak=$truePeak)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        integratedLufs: Double = this.integratedLufs,
        samplePeak: Float = this.samplePeak,
        blocksMeasured: Int = this.blocksMeasured,
        truePeak: Float = this.truePeak,
    ): LoudnessResult = LoudnessResult(
        integratedLufs = integratedLufs,
        samplePeak = samplePeak,
        blocksMeasured = blocksMeasured,
        truePeak = truePeak,
    )
}

/**
 * Integrated loudness, to ITU-R BS.1770-4, which is what EBU R128 and ReplayGain 2.0 both measure.
 *
 * Loudness is not amplitude. A bass-heavy track and a bright one at the same peak level sound
 * nothing alike, and the whole point of this standard is a number that agrees with what a listener
 * would say. It gets there in three steps: filter each channel the way a head and torso colour
 * sound, take the mean square over overlapping 400 ms blocks, and then throw away the blocks that
 * are too quiet to count.
 *
 * That last step is why a simple average is not good enough. A film with long silences would
 * measure far quieter than it sounds, so the standard gates twice: absolutely, dropping anything
 * below -70 LUFS, and then relatively, dropping anything more than 10 LU below the mean of what
 * survived the first gate. What is left is the loudness of the parts anyone was listening to.
 *
 * Feed interleaved float samples with [feed] and read [result] once at the end. The meter holds one
 * block of sound, and the gates need one number for each 100 ms of the programme, so an hour of
 * sound takes 36,000 numbers.
 *
 * Channel weighting follows FFmpeg's `ebur128` filter: every back and side channel counts 1.41 times,
 * because sound arriving from the side is heard as louder than the same sound in front, the LFE is
 * not counted at all, and every other channel counts once. ITU-R BS.1770-4 gives
 * 1.41 only to a speaker 60 to 120 degrees from the front, so for the back pair of 7.1 and a back
 * centre, which it counts once, this reads higher than the standard. Each channel's speaker comes
 * from the layout mask when the source declares one, and from the conventional layout for the
 * channel count otherwise: 3 is 2.1, 4 is 4.0 with a front and a back centre, 5 is 5.0, 6 is 5.1
 * with side surrounds, 7 is 6.1 and 8 is 7.1. With more channels and no mask, every channel counts
 * once.
 *
 * @param channels how many channels the source has, from 1 to 64.
 *
 * @param channelLayoutMask the native-order layout mask of the source, or null when it declared
 *        none. A mask whose speaker count differs from [channels] is ignored.
 */
public class LoudnessMeter(
    private val sampleRate: Int,
    private val channels: Int,
    channelLayoutMask: Long?,
) {
    /** A meter for a source that declared no layout mask. */
    public constructor(sampleRate: Int, channels: Int) : this(sampleRate, channels, null)

    init {
        require(sampleRate > 0) { "a loudness meter needs a real sample rate, was $sampleRate" }
        require(channels in 1..MAX_CHANNELS) { "a loudness meter handles 1 to $MAX_CHANNELS channels, got $channels" }
    }

    private val weights: FloatArray = run {
        val mask = channelLayoutMask?.takeIf { it.countOneBits() == channels }
            ?: MixLayout.forUnmaskedSource(channels)?.mask
        val speakers = mask?.let { m -> (0 until 64).filter { bit -> (m shr bit) and 1L == 1L } }
        FloatArray(channels) { channel -> speakers?.let { weightOf(it[channel]) } ?: 1.0f }
    }

    private val preFilter = BiquadCoefficients.preFilter(sampleRate)
    private val rlbFilter = BiquadCoefficients.rlb(sampleRate)

    /** Per channel: x1, x2, y1, y2 for each of the two filters. The second one's x is the first one's y. */
    private val preState = DoubleArray(channels * 4)
    private val rlbState = DoubleArray(channels * 4)

    private val blockFrames = (sampleRate * BLOCK_MILLIS / 1000).coerceAtLeast(1)
    private val stepFrames = (sampleRate * STEP_MILLIS / 1000).coerceAtLeast(1)

    /** Running sum of squares per channel for the block being filled. */
    private val blockSums = DoubleArray(channels)
    private var framesInStep = 0

    /** The last three steps' sums, so a 400 ms block is four steps: three remembered plus this one. */
    private val history = ArrayDeque<DoubleArray>()

    private val blockLoudness = ArrayList<Double>()
    private var peak = 0f

    /** The samples of each channel that the next sample's filter still reads, oldest first. */
    private val truePeakHistory = DoubleArray(channels * (TRUE_PEAK_TAPS - 1))
    private val truePeakLine = DoubleArray(TRUE_PEAK_TAPS - 1 + TRUE_PEAK_BLOCK)
    private var truePeak = 0.0

    /** False filters every block, which a test compares with. */
    internal var skipsQuietBlocks: Boolean = true

    /** Samples the true peak's filter ran over, for tests. */
    internal var oversampledFrames: Long = 0
        private set

    private var read = false

    /** Feeds [frames] sample frames of interleaved [samples]. */
    public fun feed(samples: FloatArray, frames: Int) {
        check(!read) { "a loudness meter cannot be fed after its result has been read" }
        require(frames >= 0) { "frames must not be negative, was $frames" }
        require(frames * channels <= samples.size) {
            "$frames frames of $channels channels need ${frames * channels} samples, got ${samples.size}"
        }
        measureTruePeak(samples, frames)
        var from = 0
        while (from < frames) {
            val count = minOf(stepFrames - framesInStep, frames - from)
            for (channel in 0 until channels) weigh(samples, from, count, channel)
            from += count
            framesInStep += count
            if (framesInStep == stepFrames) closeStep()
        }
    }

    /**
     * Puts [count] frames of one [channel] from frame [from] through both filters, and adds their squares
     * to the step's sum. The filters' memory stays in local variables: kept in arrays, each sample waited
     * for the store of the one before it (#1876).
     */
    private fun weigh(samples: FloatArray, from: Int, count: Int, channel: Int) {
        val pre = preFilter
        val rlb = rlbFilter
        val at = channel * 4
        var preX1 = preState[at]
        var preX2 = preState[at + 1]
        // The first filter's output is the second one's input, so its last two outputs serve both.
        var midX1 = preState[at + 2]
        var midX2 = preState[at + 3]
        var outY1 = rlbState[at + 2]
        var outY2 = rlbState[at + 3]
        var sum = blockSums[channel]
        var highest = peak
        var index = from * channels + channel
        for (frame in 0 until count) {
            // A sample that is not a number counts as silence: the filters would keep it (#1243).
            val given = samples[index]
            index += channels
            val raw = if (given.isFinite()) given else 0f
            val magnitude = if (raw < 0f) -raw else raw
            if (magnitude > highest) highest = magnitude
            val x = raw.toDouble()
            val mid = pre.b0 * x + pre.b1 * preX1 + pre.b2 * preX2 - pre.a1 * midX1 - pre.a2 * midX2
            val out = rlb.b0 * mid + rlb.b1 * midX1 + rlb.b2 * midX2 - rlb.a1 * outY1 - rlb.a2 * outY2
            preX2 = preX1
            preX1 = x
            midX2 = midX1
            midX1 = mid
            outY2 = outY1
            outY1 = out
            sum += out * out
        }
        preState[at] = preX1
        preState[at + 1] = preX2
        preState[at + 2] = midX1
        preState[at + 3] = midX2
        rlbState[at + 2] = outY1
        rlbState[at + 3] = outY2
        blockSums[channel] = sum
        peak = highest
    }

    /**
     * Runs [samples] through the four phases of the Annex 2 interpolation filter and keeps the
     * largest magnitude they give, in blocks of [TRUE_PEAK_BLOCK] frames of one channel.
     *
     * The filter answers at most [TRUE_PEAK_GAIN] times its largest input, so a block whose largest
     * sample cannot reach the peak found so far is skipped, which is most of them (#1270).
     */
    private fun measureTruePeak(samples: FloatArray, frames: Int) {
        val held = TRUE_PEAK_TAPS - 1
        val line = truePeakLine
        for (channel in 0 until channels) {
            val row = channel * held
            truePeakHistory.copyInto(line, 0, row, row + held)
            var from = 0
            while (from < frames) {
                val count = minOf(TRUE_PEAK_BLOCK, frames - from)
                for (at in 0 until count) {
                    val sample = samples[(from + at) * channels + channel]
                    line[held + at] = if (sample.isFinite()) sample.toDouble() else 0.0
                }
                var largest = 0.0
                for (at in 0 until held + count) {
                    val magnitude = if (line[at] < 0) -line[at] else line[at]
                    if (magnitude > largest) largest = magnitude
                }
                if (largest * TRUE_PEAK_GAIN > truePeak || !skipsQuietBlocks) oversample(line, count)
                line.copyInto(line, 0, count, count + held)
                from += count
            }
            line.copyInto(truePeakHistory, row, 0, held)
        }
    }

    /**
     * Filters the [count] newest samples of [line], each after the samples before it.
     *
     * Each phase has a mirror phase with its taps in reverse. So the samples are taken in pairs from both
     * ends: with A the pairs' sums times the taps' even half and B their differences times the odd half,
     * one phase gives A + B and its mirror A - B, and the larger magnitude of the two is |A| + |B|. That is
     * half the work of four phases, which counts because loud music needs nearly every block (#1876).
     */
    private fun oversample(line: DoubleArray, count: Int) {
        oversampledFrames += count
        val taps = TRUE_PEAK_HALVES
        val pe0 = taps[0]
        val pe1 = taps[1]
        val pe2 = taps[2]
        val pe3 = taps[3]
        val pe4 = taps[4]
        val pe5 = taps[5]
        val po0 = taps[6]
        val po1 = taps[7]
        val po2 = taps[8]
        val po3 = taps[9]
        val po4 = taps[10]
        val po5 = taps[11]
        val qe0 = taps[12]
        val qe1 = taps[13]
        val qe2 = taps[14]
        val qe3 = taps[15]
        val qe4 = taps[16]
        val qe5 = taps[17]
        val qo0 = taps[18]
        val qo1 = taps[19]
        val qo2 = taps[20]
        val qo3 = taps[21]
        val qo4 = taps[22]
        val qo5 = taps[23]
        var found = truePeak
        for (newest in TRUE_PEAK_TAPS - 1 until TRUE_PEAK_TAPS - 1 + count) {
            val new0 = line[newest]
            val old0 = line[newest - 11]
            val new1 = line[newest - 1]
            val old1 = line[newest - 10]
            val new2 = line[newest - 2]
            val old2 = line[newest - 9]
            val new3 = line[newest - 3]
            val old3 = line[newest - 8]
            val new4 = line[newest - 4]
            val old4 = line[newest - 7]
            val new5 = line[newest - 5]
            val old5 = line[newest - 6]
            val sum0 = new0 + old0
            val gap0 = new0 - old0
            val sum1 = new1 + old1
            val gap1 = new1 - old1
            val sum2 = new2 + old2
            val gap2 = new2 - old2
            val sum3 = new3 + old3
            val gap3 = new3 - old3
            val sum4 = new4 + old4
            val gap4 = new4 - old4
            val sum5 = new5 + old5
            val gap5 = new5 - old5
            val outer = abs(pe0 * sum0 + pe1 * sum1 + pe2 * sum2 + pe3 * sum3 + pe4 * sum4 + pe5 * sum5) +
                abs(po0 * gap0 + po1 * gap1 + po2 * gap2 + po3 * gap3 + po4 * gap4 + po5 * gap5)
            val inner = abs(qe0 * sum0 + qe1 * sum1 + qe2 * sum2 + qe3 * sum3 + qe4 * sum4 + qe5 * sum5) +
                abs(qo0 * gap0 + qo1 * gap1 + qo2 * gap2 + qo3 * gap3 + qo4 * gap4 + qo5 * gap5)
            if (outer > found) found = outer
            if (inner > found) found = inner
        }
        truePeak = found
    }

    /** The measurement. Reading it ends the meter; feeding it afterwards throws. */
    public fun result(): LoudnessResult = measure(listOf(this))

    /**
     * The measurement of this meter's sound followed by the sound of [others], as one programme.
     * Each meter measures a stretch in a format of its own, such as a stream run in another codec
     * (#706). The gates judge the blocks of all of them together. Reading it ends every meter.
     */
    @HiddenFromObjC
    @JvmSynthetic
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    public fun resultWith(others: List<LoudnessMeter>): LoudnessResult = measure(listOf(this) + others)

    /** The measurement of [meters] together, which ends each of them. */
    private fun measure(meters: List<LoudnessMeter>): LoudnessResult {
        for (meter in meters) meter.read = true
        val samplePeak = meters.maxOf { it.peak }
        val truePeakFound = meters.maxOf { maxOf(it.peak, it.truePeak.toFloat()) }
        val blockLoudness = meters.flatMap { it.blockLoudness }
        fun result(lufs: Double, blocks: Int) = LoudnessResult(lufs, samplePeak, blocks, truePeakFound)
        if (blockLoudness.isEmpty()) {
            return result(Double.NEGATIVE_INFINITY, 0)
        }
        // The absolute gate, then the relative one against the mean of what survived it. Both are
        // means of POWER and not of decibels, which is why each stage re-derives its own sum.
        val aboveAbsolute = blockLoudness.filter { it > ABSOLUTE_GATE_LUFS }
        if (aboveAbsolute.isEmpty()) {
            return result(Double.NEGATIVE_INFINITY, 0)
        }
        val relativeThreshold = meanLoudness(aboveAbsolute) + RELATIVE_GATE_LU
        val counted = aboveAbsolute.filter { it > relativeThreshold }
        if (counted.isEmpty()) {
            return result(meanLoudness(aboveAbsolute), aboveAbsolute.size)
        }
        return result(meanLoudness(counted), counted.size)
    }

    /** The loudness of a set of blocks: the mean of their POWER, expressed in LUFS. */
    private fun meanLoudness(blocks: List<Double>): Double {
        var power = 0.0
        for (loudness in blocks) power += 10.0.pow((loudness + LOUDNESS_OFFSET) / 10.0)
        return -LOUDNESS_OFFSET + 10.0 * log10(power / blocks.size)
    }

    private fun closeStep() {
        history.addLast(blockSums.copyOf())
        blockSums.fill(0.0)
        framesInStep = 0
        if (history.size > BLOCK_STEPS) history.removeFirst()
        if (history.size < BLOCK_STEPS) return

        var weighted = 0.0
        for (channel in 0 until channels) {
            if (weights[channel] == 0f) continue
            var sum = 0.0
            for (step in history) sum += step[channel]
            weighted += weights[channel] * (sum / (stepFrames * BLOCK_STEPS))
        }
        if (weighted > 0.0) blockLoudness += -0.691 + 10.0 * log10(weighted)
    }

    private companion object {
        /** The LFE and the second LFE, which BS.1770 leaves out. */
        val LFE_SPEAKERS = setOf(3, 35)

        /**
         * Back left, back right, back centre, side left, side right, the three top back speakers and
         * the two surround direct speakers: the set FFmpeg's `ebur128` weights 1.41.
         */
        val SURROUND_SPEAKERS = setOf(4, 5, 8, 9, 10, 15, 16, 17, 33, 34)

        fun weightOf(speaker: Int): Float = when (speaker) {
            in LFE_SPEAKERS -> 0.0f
            in SURROUND_SPEAKERS -> 1.41f
            else -> 1.0f
        }

        /** The speakers a layout mask can name. */
        const val MAX_CHANNELS = 64

        const val BLOCK_MILLIS = 400
        const val STEP_MILLIS = 100

        /** Four 100 ms steps make one 400 ms block, which is the standard's 75 percent overlap. */
        const val BLOCK_STEPS = 4

        const val ABSOLUTE_GATE_LUFS = -70.0
        const val RELATIVE_GATE_LU = -10.0

        /** The standard's -0.691 offset, carried through the power/decibel conversions. */
        const val LOUDNESS_OFFSET = 0.691

        /** The true peak's oversampling, as four phases with this many taps: BS.1770-4 Annex 2. */
        const val TRUE_PEAK_TAPS = 12

        /** Frames of one channel whose largest sample decides whether they are filtered. */
        const val TRUE_PEAK_BLOCK = 64

        /**
         * The 48 taps of the Annex 2 interpolation filter, one row of 12 for each phase, applied to
         * the newest sample first. Each later phase is the reverse of an earlier one.
         */
        val TRUE_PEAK_FILTER: Array<DoubleArray> = arrayOf(
            doubleArrayOf(
                0.0017089843750, 0.0109863281250, -0.0196533203125, 0.0332031250000, -0.0594482421875, 0.1373291015625,
                0.9721679687500, -0.1022949218750, 0.0476074218750, -0.0266113281250, 0.0148925781250, -0.0083007812500,
            ),
            doubleArrayOf(
                -0.0291748046875, 0.0292968750000, -0.0517578125000, 0.0891113281250, -0.1665039062500, 0.4650878906250,
                0.7797851562500, -0.2003173828125, 0.1015625000000, -0.0582275390625, 0.0330810546875, -0.0189208984375,
            ),
            doubleArrayOf(
                -0.0189208984375, 0.0330810546875, -0.0582275390625, 0.1015625000000, -0.2003173828125, 0.7797851562500,
                0.4650878906250, -0.1665039062500, 0.0891113281250, -0.0517578125000, 0.0292968750000, -0.0291748046875,
            ),
            doubleArrayOf(
                -0.0083007812500, 0.0148925781250, -0.0266113281250, 0.0476074218750, -0.1022949218750, 0.9721679687500,
                0.1373291015625, -0.0594482421875, 0.0332031250000, -0.0196533203125, 0.0109863281250, 0.0017089843750,
            ),
        )

        /**
         * The first two phases of [TRUE_PEAK_FILTER], each as the even halves of its first six taps and
         * then the odd ones: the half sum and the half difference of a tap and the one as far from the
         * other end. The last two phases are these two in reverse.
         */
        val TRUE_PEAK_HALVES: DoubleArray = DoubleArray(24) { at ->
            val taps = TRUE_PEAK_FILTER[at / 12]
            val tap = taps[at % 6]
            val mirror = taps[TRUE_PEAK_TAPS - 1 - at % 6]
            if (at % 12 < 6) (tap + mirror) / 2 else (tap - mirror) / 2
        }

        /** The most the filter raises its largest input: the largest sum of one phase's taps without their signs. */
        val TRUE_PEAK_GAIN: Double = TRUE_PEAK_FILTER.maxOf { taps -> taps.sumOf { if (it < 0) -it else it } }
    }
}

/**
 * One biquad, in double precision because the RLB filter's poles sit very close to the unit circle
 * at low sample rates and a `Float` accumulates enough error there to move the answer.
 */
internal class BiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    /** Direct form 1 over [state], four doubles per channel at `channel * 4`. */
    fun step(x: Double, state: DoubleArray, channel: Int): Double {
        val at = channel * 4
        val x1 = state[at]
        val x2 = state[at + 1]
        val y1 = state[at + 2]
        val y2 = state[at + 3]
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        state[at + 1] = x1
        state[at] = x
        state[at + 3] = y1
        state[at + 2] = y
        return y
    }

    companion object {
        /**
         * The head-and-torso shelf: a high shelf of about +4 dB near 1.7 kHz.
         *
         * The constants are the standard's own, and they are given at 48 kHz there. Deriving them
         * from the design formulas instead is what makes this correct at 44.1 and 96 too, which a
         * table of 48 kHz numbers would not be.
         */
        fun preFilter(sampleRate: Int): BiquadCoefficients {
            val f0 = 1681.974450955533
            val gainDb = 3.999843853973347
            val q = 0.7071752369554196
            val k = tan(PI * f0 / sampleRate)
            val vh = 10.0.pow(gainDb / 20.0)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + k / q + k * k
            return BiquadCoefficients(
                b0 = (vh + vb * k / q + k * k) / a0,
                b1 = 2.0 * (k * k - vh) / a0,
                b2 = (vh - vb * k / q + k * k) / a0,
                a1 = 2.0 * (k * k - 1.0) / a0,
                a2 = (1.0 - k / q + k * k) / a0,
            )
        }

        /** A second-order Butterworth low-pass at [cutoffHz], with unity gain at DC. */
        fun lowPass(sampleRate: Int, cutoffHz: Double): BiquadCoefficients {
            val q = 0.7071067811865476
            val k = tan(PI * cutoffHz / sampleRate)
            val a0 = 1.0 + k / q + k * k
            val b0 = k * k / a0
            return BiquadCoefficients(
                b0 = b0,
                b1 = 2.0 * b0,
                b2 = b0,
                a1 = 2.0 * (k * k - 1.0) / a0,
                a2 = (1.0 - k / q + k * k) / a0,
            )
        }

        /** The RLB weighting: a high pass at about 38 Hz, which is what takes rumble out of the answer. */
        fun rlb(sampleRate: Int): BiquadCoefficients {
            val f0 = 38.13547087602444
            val q = 0.5003270373238773
            val k = tan(PI * f0 / sampleRate)
            val a0 = 1.0 + k / q + k * k
            return BiquadCoefficients(
                b0 = 1.0,
                b1 = -2.0,
                b2 = 1.0,
                a1 = 2.0 * (k * k - 1.0) / a0,
                a2 = (1.0 - k / q + k * k) / a0,
            )
        }
    }
}
