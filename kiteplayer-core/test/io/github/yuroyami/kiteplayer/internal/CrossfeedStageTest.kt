package io.github.yuroyami.kiteplayer.internal

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.log10
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Crossfeed for headphones (#1674). */
class CrossfeedStageTest {
    private class Heard(val db: Double, val delayMs: Double)

    /** What a tone of [hz] that is only on the left becomes in each ear at full strength, once it has settled. */
    private fun ears(hz: Int): Pair<Heard, Heard> {
        val samples = FloatArray(RATE * 2) { if (it % 2 == 0) (0.5 * sin(2 * PI * hz * (it / 2) / RATE)).toFloat() else 0f }
        CrossfeedStage(2, RATE).apply { set(1f) }.apply(samples, RATE)
        fun heard(side: Int): Heard {
            var inPhase = 0.0
            var quadrature = 0.0
            for (frame in RATE / 2 until RATE) {
                val angle = 2 * PI * hz * frame / RATE
                inPhase += samples[frame * 2 + side] * sin(angle)
                quadrature += samples[frame * 2 + side] * cos(angle)
            }
            val level = hypot(inPhase, quadrature) * 2 / (RATE / 2) / 0.5
            return Heard(20 * log10(level), -atan2(quadrature, inPhase) / (2 * PI * hz) * 1000)
        }
        return heard(0) to heard(1)
    }

    @Test
    fun lowTonesCrossWithASmallDelayAndHighTonesStay() {
        val (ownLow, otherLow) = ears(50)
        assertEquals(-3.5, otherLow.db - ownLow.db, 0.2, "a low tone in the other ear")
        assertEquals(0.227, otherLow.delayMs, 0.02, "the delay of a low tone")
        val (_, otherMiddle) = ears(700)
        assertEquals(-11.0, otherMiddle.db, 0.2, "a tone at the corner")
        assertEquals(0.178, otherMiddle.delayMs, 0.02, "the delay at the corner")
        val (ownHigh, otherHigh) = ears(7_000)
        assertTrue(otherHigh.db < -27.0, "a high tone crossed at ${otherHigh.db} dB")
        assertEquals(0.0, ownHigh.db, 0.25, "a high tone in its own ear")
    }

    @Test
    fun aMonoSoundIsUnchangedAndTheSumOfTheSidesToo() {
        val random = Random(7)
        val mono = FloatArray(4_000).also { for (i in it.indices step 2) { it[i] = random.nextFloat() - 0.5f; it[i + 1] = it[i] } }
        val heard = mono.copyOf()
        CrossfeedStage(2, RATE).apply { set(1f) }.apply(heard, 2_000)
        assertContentEquals(mono, heard)

        val stereo = FloatArray(4_000) { random.nextFloat() - 0.5f }
        val mixed = stereo.copyOf()
        CrossfeedStage(2, RATE).apply { set(0.6f) }.apply(mixed, 2_000)
        for (i in stereo.indices step 2) assertEquals(stereo[i] + stereo[i + 1], mixed[i] + mixed[i + 1], 1e-5f)
    }

    @Test
    fun aChangeGlidesAndOffCostsNothing() {
        val stage = CrossfeedStage(2, RATE)
        assertTrue(stage.isIdentity)
        val held = FloatArray(RATE) { if (it % 2 == 0) 0.5f else 0f }
        stage.apply(held.copyOf(), RATE / 2)
        stage.set(1f)
        val heard = held.copyOf()
        stage.apply(heard, RATE / 2)
        for (i in 2 until heard.size step 2) assertTrue(heard[i - 2] - heard[i] < 0.002f, "a jump at frame ${i / 2}")
        assertEquals(0.3f, heard[heard.size - 2], 0.001f)
        stage.set(0f)
        stage.apply(held.copyOf(), RATE / 2)
        assertTrue(stage.isIdentity)
        assertTrue(CrossfeedStage(6, RATE).apply { set(1f) }.isIdentity, "surround speakers are no headphones")
    }

    private companion object {
        const val RATE = 48_000
    }
}
