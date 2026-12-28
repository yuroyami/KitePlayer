package io.github.yuroyami.kiteplayer

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest

/** The colour matrix of the picture and its corrections for colour blind viewers (#1655). */
class VideoColorMatrixTest {
    private fun VideoColorMatrix.on(color: List<Double>): List<Double> =
        List(3) { row -> ((0..2).sumOf { values[row * 4 + it] * color[it] } + values[row * 4 + 3]).coerceIn(0.0, 1.0) }

    /** The full matrices of Machado, Oliveira and Fernandes (2009), table 1, severity 1.0. */
    private val published = mapOf(
        ColorBlindness.Protan to listOf(0.152286, 1.052583, -0.204868, 0.114503, 0.786281, 0.099216, -0.003882, -0.048116, 1.051998),
        ColorBlindness.Deutan to listOf(0.367322, 0.860646, -0.227968, 0.280085, 0.672501, 0.047413, -0.011820, 0.042940, 0.968881),
        ColorBlindness.Tritan to listOf(1.255528, -0.076749, -0.178779, -0.078411, 0.930809, 0.147602, 0.004733, 0.691367, 0.303900),
    )

    private fun seen(kind: ColorBlindness, color: List<Double>): List<Double> =
        List(3) { row -> (0..2).sumOf { published.getValue(kind)[row * 3 + it] * color[it] }.coerceIn(0.0, 1.0) }

    private fun distance(a: List<Double>, b: List<Double>): Double = sqrt(a.indices.sumOf { (a[it] - b[it]) * (a[it] - b[it]) })

    @Test
    fun aViewerTellsColoursApartAfterTheCorrection() {
        val alike = mapOf(
            ColorBlindness.Protan to (listOf(0.8, 0.2, 0.2) to listOf(0.35, 0.4, 0.2)),
            ColorBlindness.Deutan to (listOf(0.8, 0.3, 0.2) to listOf(0.45, 0.5, 0.2)),
            ColorBlindness.Tritan to (listOf(0.2, 0.6, 0.9) to listOf(0.2, 0.7, 0.5)),
        )
        for ((kind, pair) in alike) {
            val before = distance(seen(kind, pair.first), seen(kind, pair.second))
            val matrix = VideoColorMatrix.forColorBlindness(kind)
            val after = distance(seen(kind, matrix.on(pair.first)), seen(kind, matrix.on(pair.second)))
            assertTrue(after > before * 2.5, "$kind sees them $before apart, and $after with the correction")
        }
    }

    /** The colours of a chart, worked out step by step: what is lost, and where it goes. */
    @Test
    fun aChartGetsThePublishedCorrection() {
        val chart = listOf(listOf(0.7, 0.3, 0.3), listOf(0.3, 0.6, 0.3), listOf(0.3, 0.4, 0.7), listOf(0.6, 0.6, 0.3), listOf(0.4, 0.6, 0.6))
        for (kind in ColorBlindness.entries) for (color in chart) {
            val sees = List(3) { row -> (0..2).sumOf { published.getValue(kind)[row * 3 + it] * color[it] } }
            val (red, green, blue) = List(3) { color[it] - sees[it] }
            val expected = when (kind) {
                ColorBlindness.Tritan -> listOf(color[0] + red + 0.7 * blue, color[1] + green + 0.7 * blue, color[2] + blue)
                else -> listOf(color[0], color[1] + 0.7 * red + green, color[2] + 0.7 * red + blue)
            }.map { it.coerceIn(0.0, 1.0) }
            val got = VideoColorMatrix.forColorBlindness(kind).on(color)
            assertTrue(got.indices.all { abs(got[it] - expected[it]) < 1e-5 }, "$kind $color gave $got and not $expected")
        }
    }

    @Test
    fun greyStaysGreyAndNoStrengthChangesNothing() {
        for (kind in ColorBlindness.entries) {
            for (level in listOf(0.0, 0.25, 0.5, 1.0)) {
                val got = VideoColorMatrix.forColorBlindness(kind).on(listOf(level, level, level))
                assertTrue(got.all { abs(it - level) < 1e-5 }, "$kind made $got of the grey $level")
            }
            assertTrue(VideoColorMatrix.forColorBlindness(kind, 0f).isIdentity)
            assertFailsWith<IllegalArgumentException> { VideoColorMatrix.forColorBlindness(kind, 1.1f) }
            assertFailsWith<IllegalArgumentException> { VideoColorMatrix.forColorBlindness(kind, Float.NaN) }
        }
    }

    @Test
    fun twoMatricesJoinedDoWhatTheyDoOneAfterTheOther() {
        val color = listOf(0.4, 0.5, 0.3)
        val joined = VideoColorMatrix.Sepia.then(VideoColorMatrix.Inverted).on(color)
        val steps = VideoColorMatrix.Inverted.on(VideoColorMatrix.Sepia.on(color))
        assertTrue(joined.indices.all { abs(joined[it] - steps[it]) < 1e-6 }, "$joined and $steps")
        assertEquals(VideoColorMatrix.Sepia, VideoColorMatrix.Identity.then(VideoColorMatrix.Sepia))
        assertEquals(VideoColorMatrix.Sepia, VideoColorMatrix.Sepia.then(VideoColorMatrix.Identity))
    }

    @Test
    fun theControlsComeFirstAndTheMatrixThatChangesNothingLeavesThemAlone() {
        val controls = VideoAdjustments(brightness = 0.1f, contrast = 1.2f, saturation = 0.7f, hueDegrees = 20f)
        assertContentEquals(controls.toColorMatrix(), controls.copy(colors = VideoColorMatrix.Identity).toColorMatrix())
        assertTrue(VideoAdjustments(colors = VideoColorMatrix.Identity).isIdentity)
        val both = controls.copy(colors = VideoColorMatrix.Inverted)
        assertTrue(!both.isIdentity)
        val plain = controls.toColorMatrix()
        val turned = both.toColorMatrix()
        for (row in 0..2) {
            for (column in 0..2) assertEquals(-plain[row * 5 + column], turned[row * 5 + column], 1e-6f)
            assertEquals(1f - plain[row * 5 + 4], turned[row * 5 + 4], 1e-6f)
        }
        assertContentEquals(plain.copyOfRange(15, 20), turned.copyOfRange(15, 20), "the opacity does not change")
    }

    @Test
    fun anythingButTwelveNumbersIsRefused() {
        assertFailsWith<IllegalArgumentException> { VideoColorMatrix(List(9) { 1f }) }
        assertFailsWith<IllegalArgumentException> { VideoColorMatrix(List(12) { Float.NaN }) }
    }

    @Test
    fun aMementoCarriesTheMatrix() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000))
        val player = KitePlayer(harness.core)
        val look = VideoAdjustments(gamma = 1.2f, colors = VideoColorMatrix.forColorBlindness(ColorBlindness.Tritan, 0.4f))
        player.open(MediaItem("scripted://a"))
        player.setVideoAdjustments(look)
        harness.run(100.milliseconds)
        val kept = player.memento() ?: error("no memento")
        assertEquals(look, PlayerMemento.fromProperties(kept.asProperties()).videoAdjustments)
        harness.close()
    }
}
