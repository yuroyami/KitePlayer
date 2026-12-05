package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.SmoothMotion
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The mix of each refresh for smooth motion (#696): a 24 fps bar on a 60 Hz display gives every
 * frame the same share of the light with the mix, and the 3:2 cadence without it.
 */
class SmoothMotionTest {

    // A 60 Hz refresh and a 24 fps frame, rounded to nanoseconds so that a frame is exactly 2.5 refreshes.
    private val refresh60 = 16_666_666L
    private val frame24 = 41_666_665L

    /** One refresh: the frame on screen, the weight of the next one, and where the bar's light sits. */
    private class Shown(val frame: Int, val weight: Float, val centroid: Double)

    /**
     * Draws a bar that moves [step] pixels a frame on a line of pixels, for [refreshes] refreshes,
     * and mixes the two frames of each refresh in linear light, as a blending renderer does.
     */
    private fun play(frameNanos: Long, refreshNanos: Long, refreshes: Int, smooth: Boolean, step: Int = 10): List<Shown> =
        (0 until refreshes).map { index ->
            val now = index * refreshNanos
            val shown = (now / frameNanos).toInt()
            val weight = if (smooth) {
                SmoothMotion.nextFrameWeight(shown * frameNanos, (shown + 1) * frameNanos, now, refreshNanos)
            } else {
                0f
            }
            val line = DoubleArray(step * ((refreshes * refreshNanos / frameNanos).toInt() + 4))
            fun bar(frame: Int, light: Double) {
                for (x in frame * step until frame * step + 4) line[x] += light
            }
            bar(shown, 1.0 - weight)
            bar(shown + 1, weight.toDouble())
            val total = line.sum()
            val centroid = line.indices.sumOf { it * line[it] } / total
            Shown(shown, weight, centroid)
        }

    @Test
    fun aBarAt24FpsOn60HzGivesEveryFrameTheSameShareWithTheMix() {
        val shown = play(frame24, refresh60, 60, smooth = true)
        val share = DoubleArray(30)
        shown.forEach { refresh ->
            share[refresh.frame] += 1.0 - refresh.weight
            share[refresh.frame + 1] += refresh.weight.toDouble()
        }
        for (frame in 1 until 23) assertEquals(2.5, share[frame], 1e-3, "frame $frame had ${share[frame]} refreshes of light")
        // Only the refresh that a frame change falls inside is mixed: one in five at 24 on 60.
        assertEquals(12, shown.count { it.weight > 0f && it.weight < 1f })
        // The bar's light never runs backwards.
        shown.zipWithNext().forEach { (a, b) -> assertTrue(b.centroid >= a.centroid - 1e-9) }
    }

    @Test
    fun aBarAt24FpsOn60HzKeepsThe3To2CadenceWithoutTheMix() {
        val shown = play(frame24, refresh60, 60, smooth = false)
        val holds = shown.groupBy { it.frame }.values.map { it.size }.dropLast(1)
        assertEquals(List(holds.size) { if (it % 2 == 0) 3 else 2 }, holds)
        assertTrue(shown.all { it.weight == 0f })
    }

    @Test
    fun aFilmAt23976FpsOn60HzIsMixed() {
        assertTrue(SmoothMotion.mixes(41_708_375L, refresh60))
        val weights = play(41_708_375L, refresh60, 120, smooth = true).map { it.weight }
        assertTrue(weights.any { it > 0.1f && it < 0.9f })
    }

    @Test
    fun aWholeNumberOfRefreshesIsNotMixed() {
        val cases = listOf(
            33_333_333L to refresh60, // 30 fps on 60 Hz
            40_000_000L to 20_000_000L, // 25 fps on 50 Hz
            frame24 to 20_833_333L, // 24 fps on 48 Hz
            33_366_700L to refresh60, // 29.97 fps on 60 Hz
            refresh60 to refresh60, // 60 fps on 60 Hz
            8_333_333L to refresh60, // 120 fps on 60 Hz
        )
        for ((frame, refresh) in cases) {
            assertFalse(SmoothMotion.mixes(frame, refresh), "$frame on $refresh was mixed")
            val weights = play(frame, refresh, 60, smooth = true).map { it.weight }
            assertTrue(weights.all { it == 0f || it == 1f }, "$frame on $refresh gave $weights")
        }
    }

    @Test
    fun twoFramesFromEitherSideOfASeekAreNeverMixed() {
        // The next frame is due half way through the refresh: mixed in one generation, not across two.
        val mixed = SmoothMotion.nextFrameWeight(0, frame24, frame24 - refresh60 / 2, refresh60)
        assertTrue(abs(mixed - 0.5f) < 1e-3, "one generation gave $mixed")
        assertEquals(0f, SmoothMotion.nextFrameWeight(0, frame24, frame24 - refresh60 / 2, refresh60, sameGeneration = false))
        assertEquals(1f, SmoothMotion.nextFrameWeight(0, frame24, frame24, refresh60, sameGeneration = false))
    }

    @Test
    fun aPausedPictureIsNeverMixed() {
        assertEquals(0f, SmoothMotion.nextFrameWeight(0, frame24, frame24 - refresh60 / 2, refresh60, paused = true))
        assertEquals(0f, SmoothMotion.nextFrameWeight(0, frame24, frame24 - refresh60 / 2, 0))
    }
}
