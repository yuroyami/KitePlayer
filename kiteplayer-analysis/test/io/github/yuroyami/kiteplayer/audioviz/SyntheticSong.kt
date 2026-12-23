package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Three pieces of fake music, used everywhere a test needs something to listen to.
 *
 * The point of them is the gap between them. A visualiser that shows the same picture for the pad
 * and for the drum loop is broken however good either picture looks, and no test can say so
 * unless both exist and are honestly different: one quiet and smooth, one loud and full of hits.
 *
 * Levels are deliberately far apart, because the thing being tested is whether the library copes
 * with a song being mastered quietly. The pad sits near -38 dBFS and the loop near -12.
 *
 * The same pieces, and more, sit in the tests of kiteplayer-audioviz, which cannot share a test class with these.
 */
internal object SyntheticSong {

    /** Nothing at all. The floor every other measurement is compared against. */
    fun silence(seconds: Float, sampleRate: Int = 48_000): FloatArray =
        FloatArray((seconds * sampleRate).toInt())

    /**
     * A soft chord that swells and fades, with no transients anywhere.
     *
     * This is what "calm" means to the library: quiet, smooth, and with nothing in it that a
     * beat detector could catch.
     */
    fun calmPad(seconds: Float, sampleRate: Int = 48_000): FloatArray {
        val total = (seconds * sampleRate).toInt()
        val partials = floatArrayOf(110f, 165f, 220f, 330f, 440f)
        val out = FloatArray(total)
        for (index in 0 until total) {
            val time = index.toFloat() / sampleRate
            val swell = 0.7f + 0.3f * sin(2f * PI.toFloat() * 0.15f * time)
            var sum = 0f
            for (partial in partials.indices) {
                sum += sin(2f * PI.toFloat() * partials[partial] * time + partial)
            }
            out[index] = sum / partials.size * swell * 0.045f
        }
        return out
    }

    /**
     * A drum pattern with a kick, a snare on the off beats and hats between them, plus a bass
     * note and a chord stab.
     *
     * Loud, busy and squarely on a grid, so the tempo tracker has something to find.
     */
    fun drumLoop(seconds: Float, beatsPerMinute: Float = 130f, sampleRate: Int = 48_000): FloatArray {
        val total = (seconds * sampleRate).toInt()
        val beat = 60f / beatsPerMinute
        val out = FloatArray(total)
        var noise = 4_242L
        for (index in 0 until total) {
            val time = index.toFloat() / sampleRate
            val intoBeat = time % beat
            val intoHalfBeat = time % (beat / 2f)
            val intoBar = time % (beat * 4f)

            noise = noise * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            val white = (noise shr 40).toFloat() / 8_388_608f

            // A kick is a tone that slides down fast. That slide is what makes it a kick. It starts
            // inside the range a kick detector watches rather than above it: a tone sweeping in
            // from higher up arrives as a second onset a moment after the hit, which is a fault in
            // the generator rather than in the detector.
            val kick = sin(2f * PI.toFloat() * (46f + 56f * exp(-intoBeat * 30f)) * intoBeat) *
                exp(-intoBeat * 11f) * 0.9f
            // Snares land on beats two and four.
            val sinceSnare = if (intoBar >= beat) (intoBar - beat) % (beat * 2f) else beat
            val snare = white * exp(-sinceSnare * 26f) * 0.55f
            val hat = white * exp(-intoHalfBeat * 90f) * 0.22f
            // The bass note fades rather than switching level part way through the beat. A step in
            // gain is itself a burst of low frequency energy, and a kick detector is right to call
            // that an onset, so a stepped generator quietly tests the wrong thing.
            val bass = sin(2f * PI.toFloat() * 55f * time) * 0.3f * (0.55f + 0.45f * exp(-intoBeat * 3.5f))
            var stab = 0f
            for (partial in intArrayOf(330, 415, 494, 660)) {
                stab += sin(2f * PI.toFloat() * partial * time)
            }
            stab = stab / 4f * exp(-intoBeat * 7f) * 0.45f

            out[index] = (kick + snare + hat + bass + stab).coerceIn(-1f, 1f)
        }
        return out
    }
}
