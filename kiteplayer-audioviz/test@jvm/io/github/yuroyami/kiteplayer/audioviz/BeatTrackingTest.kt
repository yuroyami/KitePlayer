package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The beat tracker on development music whose beats are known exactly (#1031). The corpus scores
 * the same way on held-out music; nothing here reads the corpus.
 */
class BeatTrackingTest {

    private val rate = 44_100

    /** A click on every beat: low thump and a short tick, nothing between beats. */
    private fun clicks(bpm: Float, seconds: Float): FloatArray {
        val beat = 60f / bpm
        return FloatArray((seconds * rate).toInt()) { index ->
            val into = (index.toFloat() / rate) % beat
            sin(2f * PI.toFloat() * 60f * into) * exp(-into * 30f) * 0.7f +
                sin(2f * PI.toFloat() * 2_000f * into) * exp(-into * 400f) * 0.3f
        }
    }

    private fun score(name: String, samples: FloatArray, truth: List<Float>, block: Int = 1_024): BeatScoring.Score {
        val found = BeatScoring.detect(samples, rate, block)
        val score = BeatScoring.match(truth, found.beats)
        val half = BeatScoring.match(truth.filterIndexed { index, _ -> index % 2 == 0 }, found.beats).f1
        val double = BeatScoring.match(
            truth.zipWithNext { a, b -> listOf(a, (a + b) / 2f) }.flatten() + truth.takeLast(1), found.beats,
        ).f1
        println(
            "$name: beat F1 ${score.f1} (precision ${score.precision}, recall ${score.recall}), median " +
                "${score.medianMillis} ms, usable after ${found.usableAfter} s, last tempo ${found.lastBpm}, " +
                "F1 against half the tempo $half and double $double",
        )
        return score
    }

    @Test
    fun theHarnessCountsEveryBeatOfAClickTrackOnTime() {
        // The scoring itself: a tracker that has a click on every beat must score almost every
        // beat, and the beats it reports must not sit a fixed distance off. If the harness dated
        // beats wrongly, this is where it would show, before any music.
        for (bpm in listOf(90f, 120f, 150f)) {
            val truth = (0 until (30f * bpm / 60f).toInt()).map { it * 60f / bpm }
            val score = score("clicks at $bpm", clicks(bpm, 30f), truth)
            assertTrue(score.f1 >= 0.9f, "clicks at $bpm scored beat F1 ${score.f1}")
            assertTrue(abs(score.medianMillis) <= 25f, "clicks at $bpm: beats sit ${score.medianMillis} ms off")
        }
    }

    private fun groove(groove: DevelopmentGroove): BeatScoring.Score = score(groove.name, groove.render(rate), groove.beats)

    @Test
    fun straightRockIsCountedOnTheTappedBeat() {
        for (groove in listOf(DevelopmentGroove.rock(100f), DevelopmentGroove.rock(120f, band = true, seed = 7))) {
            val score = groove(groove)
            assertTrue(score.f1 >= 0.7f, "${groove.name} scored beat F1 ${score.f1}")
        }
    }

    @Test
    fun funkWithSixteenthHatsIsCountedOnTheTappedBeat() {
        for (groove in listOf(DevelopmentGroove.funk(96f), DevelopmentGroove.funk(110f, band = true, seed = 8))) {
            val score = groove(groove)
            assertTrue(score.f1 >= 0.7f, "${groove.name} scored beat F1 ${score.f1}")
        }
    }

    @Test
    fun swungGroovesAreCounted() {
        for (groove in listOf(DevelopmentGroove.swing(150f), DevelopmentGroove.shuffle(96f))) {
            val score = groove(groove)
            assertTrue(score.f1 >= 0.7f, "${groove.name} scored beat F1 ${score.f1}")
        }
    }

    @Test
    fun compoundAndOddMetersAreCounted() {
        for (groove in listOf(DevelopmentGroove.sixEight(66f), DevelopmentGroove.fiveEight(180f))) {
            val score = groove(groove)
            assertTrue(score.f1 >= 0.7f, "${groove.name} scored beat F1 ${score.f1}")
        }
    }
}
