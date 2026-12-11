package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Drum grooves made in code, whose beats are known exactly: the development music of the beat
 * tracker (#1031). The held-out corpus is only ever scored, never tuned on, so every change to the
 * tracker is made against these.
 *
 * Each groove is played the way a drummer plays: every hit lands a few milliseconds off the grid
 * and a little louder or softer, from a fixed seed. The beat that a listener taps is [beats]. The
 * hats and the ride sit on a faster level than that, which is what tempts a tracker into counting
 * twice the tempo.
 */
internal class DevelopmentGroove(
    val name: String,
    /** The tapped beats per minute. */
    val bpm: Float,
    /** The tapped beats in one bar. */
    private val beatsPerBar: Int,
    /** Hits of one bar, at positions counted in tapped beats from the bar's start. */
    private val pattern: List<Hit>,
    private val seconds: Float = 30f,
    private val seed: Int = 1031,
    /** How far a hit strays from the grid, as one standard deviation in seconds. */
    private val looseness: Float = 0.008f,
    /** A bass note under each kick and a held chord each bar, as in a mix rather than a drum stem. */
    private val band: Boolean = false,
) {
    enum class Drum { Kick, Snare, Ghost, Hat, OpenHat, Ride }

    class Hit(val at: Float, val drum: Drum, val level: Float = 1f)

    val beats: List<Float> get() {
        val period = 60f / bpm
        return (0 until (seconds / period).toInt()).map { it * period }
    }

    fun render(sampleRate: Int = 44_100): FloatArray {
        val random = Random(seed)
        val out = FloatArray((seconds * sampleRate).toInt())
        val period = 60f / bpm
        val bar = period * beatsPerBar
        var start = 0f
        var barIndex = 0
        while (start < seconds) {
            for (hit in pattern) {
                val jitter = (random.nextFloat() + random.nextFloat() + random.nextFloat() - 1.5f) * 2f * looseness
                val time = start + hit.at * period + jitter
                val level = hit.level * (0.85f + 0.3f * random.nextFloat())
                if (time >= 0f) add(out, sampleRate, time, hit.drum, level, random.nextInt())
                if (band && hit.drum == Drum.Kick) bass(out, sampleRate, time, period * 0.9f, barIndex)
            }
            if (band) chord(out, sampleRate, start, bar, barIndex)
            start += bar
            barIndex++
        }
        for (index in out.indices) out[index] = out[index].coerceIn(-1f, 1f)
        return out
    }

    private fun add(out: FloatArray, rate: Int, time: Float, drum: Drum, level: Float, seed: Int) {
        val first = (time * rate).toInt()
        val length = (rate * if (drum == Drum.Ride || drum == Drum.OpenHat) 0.6f else 0.35f).toInt()
        var noise = seed.toLong() or 1L
        var previous = 0f
        for (offset in 0 until length) {
            val index = first + offset
            if (index !in out.indices) break
            val t = offset.toFloat() / rate
            noise = noise * 6_364_136_223_846_793_005L + 1_442_695_040_888_963_407L
            val white = (noise shr 40).toFloat() / 8_388_608f
            // A first difference tilts the noise towards the top, as a cymbal's is.
            val bright = (white - previous) * 0.5f
            previous = white
            out[index] += level * when (drum) {
                Drum.Kick -> sin(2f * PI.toFloat() * (46f + 56f * exp(-t * 30f)) * t) * exp(-t * 11f) * 0.8f
                Drum.Snare -> white * exp(-t * 24f) * 0.45f + sin(2f * PI.toFloat() * 185f * t) * exp(-t * 30f) * 0.25f
                Drum.Ghost -> white * exp(-t * 40f) * 0.12f
                Drum.Hat -> bright * exp(-t * 70f) * 0.35f
                Drum.OpenHat -> bright * exp(-t * 9f) * 0.25f
                Drum.Ride -> bright * exp(-t * 7f) * 0.22f +
                    (sin(2f * PI.toFloat() * 3_150f * t) + sin(2f * PI.toFloat() * 4_710f * t)) * exp(-t * 5f) * 0.03f
            }
        }
    }

    private fun bass(out: FloatArray, rate: Int, time: Float, length: Float, bar: Int) {
        val pitch = if (bar % 4 < 2) 55f else 73.4f
        val first = (time * rate).toInt()
        for (offset in 0 until (length * rate).toInt()) {
            val index = first + offset
            if (index !in out.indices) break
            val t = offset.toFloat() / rate
            out[index] += sin(2f * PI.toFloat() * pitch * t) * 0.25f * minOf(1f, t * 200f) * exp(-t * 2.5f)
        }
    }

    private fun chord(out: FloatArray, rate: Int, time: Float, length: Float, bar: Int) {
        val root = if (bar % 4 < 2) 220f else 293.7f
        val first = (time * rate).toInt()
        for (offset in 0 until (length * rate).toInt()) {
            val index = first + offset
            if (index !in out.indices) break
            val t = offset.toFloat() / rate
            var sum = 0f
            for (ratio in floatArrayOf(1f, 1.26f, 1.5f)) sum += sin(2f * PI.toFloat() * root * ratio * t)
            // A slow swell, so the chord change is no attack of its own.
            out[index] += sum / 3f * 0.06f * minOf(1f, t * 8f)
        }
    }

    companion object {
        private fun every(step: Float, beats: Int, drum: DevelopmentGroove.Drum, level: (Int) -> Float = { 1f }) =
            (0 until (beats / step).toInt()).map { Hit(it * step, drum, level(it)) }

        /** Straight rock: hats on every eighth, kick on one and three, snare on two and four. */
        fun rock(bpm: Float = 100f, band: Boolean = false, seed: Int = 1031) = DevelopmentGroove(
            "rock at $bpm", bpm, 4,
            every(0.5f, 4, Drum.Hat) { if (it % 2 == 0) 1f else 0.7f } + listOf(
                Hit(0f, Drum.Kick), Hit(2f, Drum.Kick), Hit(2.5f, Drum.Kick, 0.8f),
                Hit(1f, Drum.Snare), Hit(3f, Drum.Snare),
            ),
            band = band, seed = seed,
        )

        /** Funk: sixteenth hats, a syncopated kick, ghost notes around the backbeat. */
        fun funk(bpm: Float = 96f, band: Boolean = false, seed: Int = 1032) = DevelopmentGroove(
            "funk at $bpm", bpm, 4,
            every(0.25f, 4, Drum.Hat) { if (it % 2 == 0) 0.9f else 0.5f } + listOf(
                Hit(0f, Drum.Kick), Hit(0.75f, Drum.Kick, 0.8f), Hit(2.5f, Drum.Kick), Hit(2.75f, Drum.Kick, 0.7f),
                Hit(1f, Drum.Snare), Hit(3f, Drum.Snare),
                Hit(1.75f, Drum.Ghost), Hit(2.25f, Drum.Ghost), Hit(3.5f, Drum.Ghost),
            ),
            band = band, seed = seed,
        )

        /**
         * Swing: the ride's spang-a-lang with its second eighth two thirds of the way through the
         * beat, the hi-hat foot on two and four, a feathered kick and scattered snare comping.
         */
        fun swing(bpm: Float = 150f, seed: Int = 1033) = DevelopmentGroove(
            "swing at $bpm", bpm, 4,
            listOf(
                Hit(0f, Drum.Ride), Hit(1f, Drum.Ride), Hit(5f / 3f, Drum.Ride, 0.7f),
                Hit(2f, Drum.Ride), Hit(3f, Drum.Ride), Hit(11f / 3f, Drum.Ride, 0.7f),
                Hit(1f, Drum.Hat, 0.8f), Hit(3f, Drum.Hat, 0.8f),
                Hit(0f, Drum.Kick, 0.25f), Hit(1f, Drum.Kick, 0.25f), Hit(2f, Drum.Kick, 0.25f), Hit(3f, Drum.Kick, 0.25f),
                Hit(2f / 3f, Drum.Ghost, 1.5f), Hit(8f / 3f, Drum.Snare, 0.35f),
            ),
            seed = seed, looseness = 0.010f,
        )

        /** A shuffle: hats on swung eighths, kick on one and three, snare on two and four. */
        fun shuffle(bpm: Float = 96f, seed: Int = 1034) = DevelopmentGroove(
            "shuffle at $bpm", bpm, 4,
            (0 until 4).flatMap { listOf(Hit(it.toFloat(), Drum.Hat), Hit(it + 2f / 3f, Drum.Hat, 0.6f)) } + listOf(
                Hit(0f, Drum.Kick), Hit(2f, Drum.Kick), Hit(1f, Drum.Snare), Hit(3f, Drum.Snare),
            ),
            seed = seed,
        )

        /**
         * 6/8: two dotted-quarter beats a bar, each of three eighths. The hats play every eighth,
         * the kick the first beat and the snare the second. The tapped beat is the dotted quarter.
         */
        fun sixEight(bpm: Float = 66f, seed: Int = 1035) = DevelopmentGroove(
            "6/8 at $bpm", bpm, 2,
            every(1f / 3f, 2, Drum.Hat) { if (it % 3 == 0) 1f else 0.6f } + listOf(
                Hit(0f, Drum.Kick), Hit(5f / 3f, Drum.Kick, 0.6f), Hit(1f, Drum.Snare),
            ),
            seed = seed,
        )

        /**
         * 5/8, grouped three and two: hats on every eighth, kick on the first of each group, snare
         * at the start of the second. The eighth is the beat, as the score counts it.
         */
        fun fiveEight(bpm: Float = 180f, seed: Int = 1036) = DevelopmentGroove(
            "5/8 at $bpm", bpm, 5,
            every(1f, 5, Drum.Hat) { if (it == 0 || it == 3) 1f else 0.6f } + listOf(
                Hit(0f, Drum.Kick), Hit(3f, Drum.Snare), Hit(4f, Drum.Kick, 0.6f),
            ),
            seed = seed,
        )
    }
}
