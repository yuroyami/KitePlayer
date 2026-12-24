package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioConfig
import io.github.yuroyami.kiteplayer.DownmixConfig
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The binaural downmix (#1013): an impulse from each speaker of a surround layout comes out at
 * each ear as the response the SADIE II database measured from that speaker's direction, and with
 * the option off the fold-down is today's, bit for bit.
 */
class BinauralStageTest {

    /** What the database's own WAV file of one direction holds: the peak of each ear and the sum of its samples. */
    private class Fingerprint(
        val azimuth: Int,
        val leftPeakAt: Int, val leftPeak: Float, val leftSum: Double,
        val rightPeakAt: Int, val rightPeak: Float, val rightSum: Double,
    )

    // Read from D1/D1_HRIR_WAV/48K_24bit/azi_<a>,0_ele_0,0.wav of the SADIE II release v2-2.
    private val wav48 = listOf(
        Fingerprint(0, 101, 0.2752218246459961f, 0.7120137214660645, 104, 0.3252373933792114f, 0.7383134365081787),
        Fingerprint(30, 100, -0.5078780651092529f, 0.8088698387145996, 116, 0.1339249610900879f, 0.7086453437805176),
        Fingerprint(90, 90, 0.5061988830566406f, 0.9328768253326416, 137, 0.08027493953704834f, 0.6849241256713867),
        Fingerprint(110, 99, 0.4768601655960083f, 0.9198023080825806, 128, 0.06957590579986572f, 0.7033652067184448),
        Fingerprint(150, 103, 0.34894025325775146f, 0.8214179277420044, 119, 0.139174222946167f, 0.6897646188735962),
        Fingerprint(180, 110, 0.20983266830444336f, 0.7329272031784058, 111, 0.21215355396270752f, 0.7195142507553101),
        Fingerprint(210, 117, 0.13224709033966064f, 0.6929875612258911, 104, 0.2882736921310425f, 0.8005867004394531),
        Fingerprint(250, 126, 0.07498812675476074f, 0.6973749399185181, 99, 0.48075711727142334f, 0.9103537797927856),
        Fingerprint(270, 136, 0.07280683517456055f, 0.6778302192687988, 99, 0.5678894519805908f, 0.9250601530075073),
        Fingerprint(330, 118, 0.1264941692352295f, 0.6942774057388306, 95, 0.5167422294616699f, 0.8260707855224609),
    )

    // The same from D1/D1_HRIR_WAV/44K_16bit.
    private val wav44 = listOf(
        Fingerprint(0, 97, -0.2808837890625f, 0.650543212890625, 100, 0.319732666015625f, 0.674957275390625),
        Fingerprint(30, 92, -0.47686767578125f, 0.739776611328125, 110, 0.1116943359375f, 0.647247314453125),
        Fingerprint(90, 91, 0.473876953125f, 0.853546142578125, 126, 0.0809326171875f, 0.6256103515625),
        Fingerprint(110, 91, 0.479766845703125f, 0.84173583984375, 118, 0.0701904296875f, 0.642547607421875),
        Fingerprint(150, 95, 0.355499267578125f, 0.75103759765625, 109, 0.14642333984375f, 0.630157470703125),
        Fingerprint(180, 101, 0.21990966796875f, 0.669647216796875, 102, 0.215972900390625f, 0.657318115234375),
        Fingerprint(210, 107, 0.139251708984375f, 0.633087158203125, 96, 0.310150146484375f, 0.731903076171875),
        Fingerprint(250, 116, 0.077239990234375f, 0.636962890625, 91, 0.472869873046875f, 0.832855224609375),
        Fingerprint(270, 125, 0.07373046875f, 0.61920166015625, 91, 0.5567626953125f, 0.84619140625),
        Fingerprint(330, 108, 0.120513916015625f, 0.63446044921875, 87, 0.450927734375f, 0.7552490234375),
    )

    private fun peakAt(response: FloatArray): Int = response.indices.maxBy { abs(response[it]) }

    private fun assertMatches(expected: Fingerprint, set: HrirSet) {
        val (left, right) = set.at(expected.azimuth)
        val what = "${expected.azimuth} degrees at ${set.rate} Hz"
        assertEquals(expected.leftPeakAt, peakAt(left), "the left peak of $what")
        assertEquals(expected.leftPeak, left[expected.leftPeakAt], FLOAT_TOLERANCE, "the left peak of $what")
        assertEquals(expected.leftSum, left.sumOf { it.toDouble() }, 1e-6, "the left sum of $what")
        assertEquals(expected.rightPeakAt, peakAt(right), "the right peak of $what")
        assertEquals(expected.rightPeak, right[expected.rightPeakAt], FLOAT_TOLERANCE, "the right peak of $what")
        assertEquals(expected.rightSum, right.sumOf { it.toDouble() }, 1e-6, "the right sum of $what")
    }

    @Test
    fun theCarriedResponsesAreTheDatabasesOwn() {
        wav48.forEach { assertMatches(it, HrirSet.rate48000) }
        wav44.forEach { assertMatches(it, HrirSet.rate44100) }
    }

    /** Plays an impulse on [channel] of [source] through a pipeline into stereo, and returns the left and right ears. */
    private fun impulse(source: AudioFormat, channel: Int, frames: Int = 400): Pair<FloatArray, FloatArray> {
        val pipeline = AudioPipeline(source, AudioFormat(source.sampleRate, 2, SampleFormat.F32), binaural = true)
        assertTrue(pipeline.isBinaural, "the binaural downmix did not take $source")
        val input = FloatArray(frames * source.channels)
        input[channel] = 1f
        // In two buffers, so the history carried between them is part of what is checked.
        val half = frames / 2
        val out = FloatArray(frames * 2)
        val first = pipeline.process(input.copyOfRange(0, half * source.channels), half)
        pipeline.output.copyInto(out, 0, 0, first * 2)
        val second = pipeline.process(input.copyOfRange(half * source.channels, frames * source.channels), frames - half)
        pipeline.output.copyInto(out, first * 2, 0, second * 2)
        assertEquals(frames, first + second)
        return FloatArray(frames) { out[2 * it] } to FloatArray(frames) { out[2 * it + 1] }
    }

    private fun assertHeardFrom(source: AudioFormat, channel: Int, azimuth: Int, set: HrirSet) {
        val (left, right) = impulse(source, channel, frames = set.taps + 144)
        val (expectedLeft, expectedRight) = set.at(azimuth)
        val what = "channel $channel of $source from $azimuth degrees"
        assertContentEquals(expectedLeft.toList(), left.take(set.taps), "the left ear of $what")
        assertContentEquals(expectedRight.toList(), right.take(set.taps), "the right ear of $what")
        assertTrue(left.drop(set.taps).all { it == 0f } && right.drop(set.taps).all { it == 0f }, "a tail after the response of $what")
    }

    @Test
    fun anImpulseFromEachSpeakerOf51ReachesEachEarAsItsDirectionsResponse() {
        for (rate in listOf(48_000, 44_100)) {
            val set = BinauralStage.responsesAt(rate)
            // FL FR FC LFE BL BR
            val back = AudioFormat(rate, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
            listOf(0 to 30, 1 to 330, 2 to 0, 4 to 110, 5 to 250).forEach { (channel, azimuth) -> assertHeardFrom(back, channel, azimuth, set) }
            // FL FR FC LFE SL SR
            val side = AudioFormat(rate, 6, SampleFormat.F32, channelLayoutMask = 0x60FL)
            listOf(4 to 110, 5 to 250).forEach { (channel, azimuth) -> assertHeardFrom(side, channel, azimuth, set) }
        }
    }

    @Test
    fun theSevenOneSpeakersSitAtTheirOwnDirections() {
        // FL FR FC LFE BL BR SL SR
        val layout = AudioFormat(48_000, 8, SampleFormat.F32, channelLayoutMask = 0x63FL)
        val set = HrirSet.rate48000
        listOf(0 to 30, 1 to 330, 2 to 0, 4 to 150, 5 to 210, 6 to 90, 7 to 270).forEach { (channel, azimuth) ->
            assertHeardFrom(layout, channel, azimuth, set)
        }
    }

    @Test
    fun theLfeIsDroppedUnlessTheDownmixFoldsItIn() {
        val layout = AudioFormat(48_000, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
        val (left, right) = impulse(layout, 3)
        assertTrue(left.all { it == 0f } && right.all { it == 0f }, "the LFE was heard")
        val folding = AudioPipeline(layout, AudioFormat(48_000, 2, SampleFormat.F32), downmix = DownmixConfig(includeLfe = true), binaural = true)
        val input = FloatArray(6 * 4).also { it[3] = 1f }
        folding.process(input, 4)
        assertEquals(0.70710677f, folding.output[0], FLOAT_TOLERANCE)
        assertEquals(0.70710677f, folding.output[1], FLOAT_TOLERANCE)
    }

    @Test
    fun anotherRateTakesTheResponsesResampled() {
        val set = BinauralStage.responsesAt(96_000)
        assertEquals(512, set.taps)
        // A response keeps its gain: the sum of a resampled response is the sum of the measured one.
        val (left, _) = set.at(30)
        val (measured, _) = HrirSet.rate48000.at(30)
        assertEquals(measured.sumOf { it.toDouble() }, left.sumOf { it.toDouble() }, 0.01)
        val layout = AudioFormat(96_000, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
        // The pipeline brings such a source down first (#1257), so the stage is asked directly.
        val stage = assertNotNull(BinauralStage.create(layout, DownmixConfig()))
        val out = FloatArray(set.taps * 2)
        stage.mix(FloatArray(set.taps * 6).also { it[0] = 1f }, out, set.taps)
        assertContentEquals(left.toList(), List(set.taps) { out[2 * it] }, "the left ear from 30 degrees at 96 kHz")
    }

    @Test
    fun stereoAndMonoAndASurroundDeviceKeepTheMixer() {
        val target = AudioFormat(48_000, 2, SampleFormat.F32)
        assertFalse(AudioPipeline(AudioFormat(48_000, 2, SampleFormat.F32), target, binaural = true).isBinaural)
        assertFalse(AudioPipeline(AudioFormat(48_000, 1, SampleFormat.F32), target, binaural = true).isBinaural)
        assertFalse(
            AudioPipeline(AudioFormat(48_000, 6, SampleFormat.F32, channelLayoutMask = 0x3FL), AudioFormat(48_000, 6, SampleFormat.F32), binaural = true).isBinaural,
        )
        assertNull(BinauralStage.create(AudioFormat(48_000, 2, SampleFormat.F32), DownmixConfig()))
        assertNotNull(BinauralStage.create(AudioFormat(48_000, 6, SampleFormat.F32), DownmixConfig()))
    }

    @Test
    fun withTheOptionOffTheFoldDownIsTodaysBitForBit() {
        assertFalse(AudioConfig().binauralDownmix, "the binaural downmix is on by default")
        val source = AudioFormat(48_000, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
        val target = AudioFormat(48_000, 2, SampleFormat.F32)
        val random = Random(1013)
        val input = FloatArray(6 * 1024) { random.nextFloat() * 2f - 1f }
        val today = AudioPipeline(source, target)
        val off = AudioPipeline(source, target, binaural = false)
        val frames = today.process(input, 1024)
        val expected = today.output.copyOf(frames * 2)
        assertEquals(frames, off.process(input, 1024))
        assertContentEquals(expected, off.output.copyOf(frames * 2))
        // And the binaural downmix is something else.
        val on = AudioPipeline(source, target, binaural = true)
        on.process(input, 1024)
        assertFalse(expected.contentEquals(on.output.copyOf(frames * 2)), "the binaural downmix changed nothing")
    }

    /** The layouts AC-3 names with side speakers, and those with speakers above, all take the stage (#1253). */
    @Test
    fun everyLayoutOfThreeChannelsOrMoreTakesTheStage() {
        val rate = 48_000
        val set = HrirSet.rate48000
        fun layout(mask: Long) = AudioFormat(rate, mask.countOneBits(), SampleFormat.F32, channelLayoutMask = mask)
        // 5.0, quad and 3.0 as FFmpeg's AC-3 decoder names them.
        assertHeardFrom(layout(0x607L), 3, 110, set)
        assertHeardFrom(layout(0x607L), 4, 250, set)
        assertHeardFrom(layout(0x603L), 2, 110, set)
        assertHeardFrom(layout(0x7L), 2, 0, set)
        // 7.1.4: the four above are heard from the direction below them.
        val above = layout(0x2D63FL)
        listOf(8 to 30, 9 to 330, 10 to 150, 11 to 210).forEach { (channel, azimuth) -> assertHeardFrom(above, channel, azimuth, set) }
        // 7.1 wide: the pair beside the centre is heard from the front pair.
        listOf(6 to 30, 7 to 330).forEach { (channel, azimuth) -> assertHeardFrom(layout(0xFFL), channel, azimuth, set) }
        // A speaker with no direction, the top centre, reaches both ears at -3 dB.
        val (left, right) = impulse(layout(0x803L), 2)
        assertEquals(0.70710677f, left[0], FLOAT_TOLERANCE)
        assertEquals(0.70710677f, right[0], FLOAT_TOLERANCE)
        assertTrue(left.drop(1).all { it == 0f })
    }

    /** A source above 48 kHz is brought down before the stage, so its cost stays that of 48 kHz (#1257). */
    @Test
    fun aHighRateSourceIsConvolvedAtTheRateOfTheMeasuredResponses() {
        fun taps(sourceRate: Int, targetRate: Int): Int? = AudioPipeline(
            AudioFormat(sourceRate, 6, SampleFormat.F32, channelLayoutMask = 0x3FL),
            AudioFormat(targetRate, 2, SampleFormat.F32),
            binaural = true,
        ).binauralTaps
        assertEquals(256, taps(192_000, 48_000))
        assertEquals(256, taps(192_000, 192_000))
        assertEquals(256, taps(176_400, 44_100))
        assertEquals(256, taps(96_000, 44_100))
        assertEquals(256, taps(48_000, 48_000))
    }

    /** The two conversions around the stage lose no frame and keep the source's timeline (#1257). */
    @Test
    fun theConversionsAroundTheStageKeepEveryFrameAndItsTime() {
        for (targetRate in listOf(48_000, 192_000, 44_100)) {
            val source = AudioFormat(192_000, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
            val pipeline = AudioPipeline(source, AudioFormat(targetRate, 2, SampleFormat.F32), binaural = true)
            var made = 0
            repeat(100) {
                val input = FloatArray(1_920 * 6) { at -> if (at % 6 == 2) 0.1f else 0f }
                made += pipeline.process(input, 1_920)
                if (it > 1) {
                    assertEquals(192_000.0 / targetRate, pipeline.pieceSlope(0), 1e-9)
                }
            }
            made += pipeline.finish()
            assertTrue(abs(made - targetRate) <= 2, "$made frames at $targetRate Hz from one second")
        }
    }

    /**
     * The stage convolves in blocks of frames and four taps at a time (#1509). What it makes is the sum
     * of the plain loop, one frame and one tap after another, whatever the length of each buffer and
     * for a response whose length is no multiple of four.
     */
    @Test
    fun theBlocksMakeTheSoundOfThePlainConvolution() {
        // A JVM or native Float sum rounds to 32 bits at each step, so equal order gives equal bits.
        // Kotlin/JS carries 64 bits until a sum is stored, so there the two differ by that rounding.
        val rounds = (0.1f + 0.2f).toDouble() == 0.30000001192092896
        val tolerance = if (rounds) 0f else 1e-5f
        for (rate in listOf(48_000, 44_100, 32_000)) {
            val source = AudioFormat(rate, 6, SampleFormat.F32, channelLayoutMask = 0x3FL)
            val stage = assertNotNull(BinauralStage.create(source, DownmixConfig()))
            val set = BinauralStage.responsesAt(rate)
            // The channels of 5.1 in order, and null for the low-frequency one, which is dropped.
            val responses = listOf(30, 330, 0, null, 110, 250).map { azimuth -> azimuth?.let { set.at(it) } }
            val random = Random(1509)
            val lengths = listOf(1_024, 1, 7, 511, 512, 513, 1_536, 3)
            val all = FloatArray(lengths.sum() * 6) { random.nextFloat() - 0.5f }
            var at = 0
            for (frames in lengths) {
                val output = FloatArray(2 * frames)
                stage.mix(all.copyOfRange(at * 6, (at + frames) * 6), output, frames)
                for (frame in 0 until frames) {
                    for (ear in 0..1) {
                        var expected = 0f
                        responses.forEachIndexed { channel, pair ->
                            val response = pair?.toList()?.get(ear) ?: return@forEachIndexed
                            var sum = 0f
                            for (tap in response.lastIndex downTo 0) {
                                val from = at + frame - tap
                                sum += response[tap] * (if (from >= 0) all[from * 6 + channel] else 0f)
                            }
                            expected += sum
                        }
                        assertEquals(expected, output[2 * frame + ear], tolerance, "ear $ear of frame ${at + frame} at $rate Hz")
                    }
                }
                at += frames
            }
        }
    }
}

// Kotlin/JS reads a FloatArray element back as a 64-bit number, so it misses a Float literal by the float's rounding.
private const val FLOAT_TOLERANCE = 1e-6f
