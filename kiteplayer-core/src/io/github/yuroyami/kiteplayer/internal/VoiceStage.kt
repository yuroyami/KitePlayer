package io.github.yuroyami.kiteplayer.internal

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * The dialogue level of a sound with no centre channel (#1789): it finds the voices in a stereo mix and
 * raises or lowers them alone.
 *
 * A film's voices are mixed equally into both sides, and most of its music is not. So the stage takes
 * the middle, half of the sum of the two sides, and splits the range of a voice into bands a sixth of
 * an octave wide. A voice is not in the difference of the two sides, and music is. So in each band the
 * stage finds how much of the difference the middle holds too, and takes that away, which removes
 * whatever stands in one side or nearer to it. Two instruments of the same band on opposite sides leave
 * a rest, whose strength follows from the difference, and only what is stronger than that rest counts
 * as a voice. That share of the band is added to both sides, or taken from them.
 *
 * The bands are only ever added to the sound, never put in its place, and their sum has no phase of its
 * own inside the range. So the stage holds nothing back, the sound keeps its time to the sample, and at
 * a level of zero [isIdentity] skips the stage and every sample stays as it was.
 *
 * In a recording in mono everything is the middle. Music cannot be told from a voice there, so
 * the range of a voice moves by half of the level only. A sound counts as mono until its sides
 * differed for [WIDE_SECONDS], and as stereo from then on, a seek included, because a scene with one voice
 * and nothing else has no sides either.
 *
 * The same stage takes the voices out of a song (#1735), which is a level of nothing. In a recording in mono
 * that would leave no song, so there the removal does nothing.
 *
 * Not thread safe, and it does not need to be: the feeder owns it, as it owns the trim.
 */
internal class VoiceStage(private val channels: Int, private val sampleRate: Int) {

    init {
        require(channels == 1 || channels == 2) { "a voice is looked for in one or two channels, not in $channels" }
        require(sampleRate > 0) { "a voice stage needs a sample rate, was $sampleRate" }
    }

    private val centres: List<Double> = generateSequence(LOWEST_HZ) { it * 2.0.pow(1 / BANDS_PER_OCTAVE) }
        .takeWhile { it < HIGHEST_HZ && it < sampleRate * 0.4 }.toList()
    private val bands = centres.size

    /** Each band is a filter of the second order whose peak is 1: `b0`, `-b0`, `a1` and `a2`. */
    private val b0 = FloatArray(bands)
    private val a1 = FloatArray(bands)
    private val a2 = FloatArray(bands)

    init {
        for ((band, hertz) in centres.withIndex()) {
            val angle = 2 * PI * hertz / sampleRate
            val alpha = sin(angle) / (2 * WIDTH)
            b0[band] = (alpha / (1 + alpha)).toFloat()
            a1[band] = (-2 * cos(angle) / (1 + alpha)).toFloat()
            a2[band] = ((1 - alpha) / (1 + alpha)).toFloat()
        }
    }

    // The memory of the filters over the middle and over the difference of the sides.
    private val middle1 = FloatArray(bands)
    private val middle2 = FloatArray(bands)
    private val side1 = FloatArray(bands)
    private val side2 = FloatArray(bands)

    /** How strong the middle and the difference are in each band lately. */
    private val middlePower = FloatArray(bands)
    private val sidePower = FloatArray(bands)

    /** What the two have in common, and how much of the difference is taken from the middle for it. */
    private val common = FloatArray(bands)
    private val taken = FloatArray(bands)
    private val takenStep = FloatArray(bands)

    /** The share of each band that is a voice, and how far it moves each frame of the current block. */
    private val share = FloatArray(bands)
    private val shareStep = FloatArray(bands)

    private val follow = (1.0 / (FOLLOW_SECONDS * sampleRate)).toFloat()
    private val settle = (BLOCK / (SETTLE_SECONDS * sampleRate)).coerceAtMost(1.0).toFloat()

    private var wantedDb = 0f
    private var db = 0f
    private val glideFrames = (sampleRate / 100).coerceAtLeast(BLOCK)
    private var glideStep = 0f

    /** How much of the voices is taken out, from 0 to 1, and where that goes. */
    private var wantedRemoval = 0f
    private var removal = 0f
    private val removalStep = BLOCK / (REMOVE_SECONDS * sampleRate).toFloat()

    /** What a voice is multiplied by, less one, with the scale that makes the bands sum to 1. */
    private var gain = 0f
    private var gainStep = 0f

    /** The same for the bands under [REMOVE_FROM_HZ], which the removal leaves alone, so the bass keeps its level. */
    private var lowGain = 0f
    private var lowGainStep = 0f
    private val lowBands = centres.count { it < REMOVE_FROM_HZ }

    /** From 0 for mono to 1 for a sound whose sides differ. */
    private var width = 0f
    private var wide = false
    private var wideFrames = 0
    private var wholeMiddle = 0f
    private var wholeSide = 0f

    private var inBlock = 0
    private var started = false

    /** True while the stage would leave every sample as it is. */
    val isIdentity: Boolean get() = wantedDb == 0f && db == 0f && wantedRemoval == 0f && removal == 0f && gain == 0f && lowGain == 0f

    /** Moves the voices by [next] decibels, over ten milliseconds once sound has passed. */
    fun set(next: Float) {
        if (next == wantedDb) return
        wantedDb = next
        if (started) glideStep = abs(next - db) * BLOCK / glideFrames else db = next
    }

    /** Takes [next] of the voices out, from 0 for none to 1 for all, over a twentieth of a second once sound has passed. */
    fun setRemoval(next: Float) {
        wantedRemoval = next.coerceIn(0f, 1f)
        if (!started) removal = wantedRemoval
    }

    /** Forgets the sound of the position that was left. That it has two sides stays known. */
    fun reset() {
        clear()
        db = wantedDb
        removal = wantedRemoval
        gain = 0f
        gainStep = 0f
        lowGain = 0f
        lowGainStep = 0f
        started = false
    }

    private fun clear() {
        for (state in listOf(middle1, middle2, side1, side2, middlePower, sidePower, common, taken, takenStep, share, shareStep)) state.fill(0f)
        wholeMiddle = 0f
        wholeSide = 0f
        inBlock = 0
    }

    /** Moves the voices in the first [frames] frames of interleaved [samples], in place. */
    fun apply(samples: FloatArray, frames: Int) {
        if (frames <= 0 || isIdentity) return
        started = true
        var at = 0
        for (frame in 0 until frames) {
            if (inBlock == 0) nextBlock()
            inBlock = (inBlock + 1) % BLOCK
            val left = samples[at]
            val right = if (channels == 2) samples[at + 1] else left
            val middle = (left + right) * 0.5f
            val side = (left - right) * 0.5f
            wholeMiddle += (middle * middle - wholeMiddle) * follow
            wholeSide += (side * side - wholeSide) * follow
            var lowVoice = 0f
            var voice = 0f
            for (band in 0 until bands) {
                val b = b0[band]
                val first = a1[band]
                val second = a2[band]
                val inMiddle = b * middle + middle1[band]
                middle1[band] = middle2[band] - first * inMiddle
                middle2[band] = -b * middle - second * inMiddle
                val inSide = b * side + side1[band]
                side1[band] = side2[band] - first * inSide
                side2[band] = -b * side - second * inSide
                middlePower[band] += (inMiddle * inMiddle - middlePower[band]) * follow
                sidePower[band] += (inSide * inSide - sidePower[band]) * follow
                common[band] += (inMiddle * inSide - common[band]) * follow
                taken[band] += takenStep[band]
                share[band] += shareStep[band]
                val found = share[band] * (inMiddle - taken[band] * inSide)
                if (band < lowBands) lowVoice += found else voice += found
            }
            gain += gainStep
            lowGain += lowGainStep
            val moved = gain * voice + lowGain * lowVoice
            samples[at] = left + moved
            if (channels == 2) samples[at + 1] = right + moved
            at += channels
        }
        if (wantedDb == 0f && db == 0f && wantedRemoval == 0f && removal == 0f && abs(gain) < SETTLED && abs(lowGain) < SETTLED) {
            gain = 0f
            gainStep = 0f
            lowGain = 0f
            lowGainStep = 0f
            clear()
        }
    }

    /** Works out where the shares and the level go over the next block. */
    private fun nextBlock() {
        if (!wide) {
            wideFrames = if (wholeSide > AUDIBLE_POWER && wholeSide > wholeMiddle * WIDE_POWER) wideFrames + BLOCK else 0
            wide = wideFrames >= WIDE_SECONDS * sampleRate
        }
        if (wide && width < 1f) width = minOf(1f, width + (BLOCK / (WIDEN_SECONDS * sampleRate)).toFloat())
        db = if (wantedDb > db) minOf(wantedDb, db + glideStep) else max(wantedDb, db - glideStep)
        removal = if (wantedRemoval > removal) minOf(wantedRemoval, removal + removalStep) else max(wantedRemoval, removal - removalStep)
        val kept = 1.0 - removal * width
        val level = 10.0.pow(db * (0.5 + 0.5 * width) / 20.0)
        gainStep = (((level * kept - 1.0) * SCALE).toFloat() - gain) / BLOCK
        lowGainStep = (((level - 1.0) * SCALE).toFloat() - lowGain) / BLOCK
        for (band in 0 until bands) {
            val power = middlePower[band]
            // Below this nobody hears it, and a filter that dies away turns subnormal and slow (#824).
            if (power < INAUDIBLE_POWER) {
                middle1[band] = 0f
                middle2[band] = 0f
                side1[band] = 0f
                side2[band] = 0f
                middlePower[band] = 0f
                sidePower[band] = 0f
                common[band] = 0f
            }
            val sides = sidePower[band]
            var part = 0f
            var voiced = if (power < INAUDIBLE_POWER) 0f else 1f
            if (voiced > 0f && sides > power * NO_SIDES) {
                part = (common[band] / sides).coerceIn(-MOST_TAKEN, MOST_TAKEN)
                val left = power - 2 * part * common[band] + part * part * sides
                val rest = sides * max(0f, 1f - part * part)
                voiced = if (left <= power * NO_SIDES) 0f else max(0f, 1f - rest / left)
            }
            takenStep[band] = (part - taken[band]) * settle / BLOCK
            shareStep[band] = (voiced - share[band]) * settle / BLOCK
        }
    }

    internal companion object {
        /** The range of a voice, in hertz. */
        const val LOWEST_HZ = 100.0
        const val HIGHEST_HZ = 6_000.0
        const val BANDS_PER_OCTAVE = 6.0

        /** The quality of a filter a sixth of an octave wide. */
        const val WIDTH = 8.651

        /** What the bands sum to in the middle of the range, turned over. */
        val SCALE: Double = 2 * WIDTH * ln(2.0) / (BANDS_PER_OCTAVE * PI)

        /** An instrument nearer to the middle than this many times its part in the difference counts as a voice. */
        const val MOST_TAKEN = 4f

        /** A difference this much weaker than the middle is none. */
        const val NO_SIDES = 1e-5f

        const val FOLLOW_SECONDS = 0.080
        const val SETTLE_SECONDS = 0.020

        const val REMOVE_SECONDS = 0.05
        const val REMOVE_FROM_HZ = 120.0

        const val WIDE_SECONDS = 0.1
        const val WIDEN_SECONDS = 0.5

        /** The sides differ when their difference is within 30 dB of the middle. A lossy codec leaves less in mono. */
        const val WIDE_POWER = 1e-3f
        const val AUDIBLE_POWER = 1e-8f
        const val INAUDIBLE_POWER = 1e-16f
        const val SETTLED = 1e-6f

        const val BLOCK = 16
    }
}
