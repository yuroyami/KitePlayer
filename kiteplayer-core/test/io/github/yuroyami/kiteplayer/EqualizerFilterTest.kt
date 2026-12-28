package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.EqualizerStage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Filters of an app's own, and the headphone profiles that hold them (#1672). */
class EqualizerFilterTest {
    private val rate = 48_000

    private fun sine(hertz: Double, frames: Int = rate) = FloatArray(frames) { (0.1 * sin(2 * PI * hertz * it / rate)).toFloat() }

    /** The gain of [settings] at [hertz], measured on a sine, in decibels. */
    private fun measured(settings: EqualizerSettings, hertz: Double): Double {
        val samples = sine(hertz)
        EqualizerStage(1, rate).apply { set(settings) }.apply(samples, rate)
        var s = 0.0
        var c = 0.0
        for (at in rate / 2 until rate) {
            s += samples[at] * sin(2 * PI * hertz * at / rate)
            c += samples[at] * cos(2 * PI * hertz * at / rate)
        }
        return 20 * log10(hypot(s, c) * 4 / rate / 0.1)
    }

    /** The gain that the analogue filter behind each kind has by its formula, in decibels. */
    private fun formula(filter: EqualizerFilter, hertz: Double): Double {
        val a = 10.0.pow(filter.gainDb / 40.0)
        val q = filter.q.toDouble()
        val w = tan(PI * hertz / rate) / tan(PI * filter.frequencyHz / rate)
        fun size(real: Double, imaginary: Double) = hypot(real, imaginary)
        val gain = when (filter.kind) {
            EqualizerFilterKind.Peak -> size(1 - w * w, a * w / q) / size(1 - w * w, w / (a * q))
            EqualizerFilterKind.LowShelf -> a * size(a - w * w, sqrt(a) * w / q) / size(1 - a * w * w, sqrt(a) * w / q)
            EqualizerFilterKind.HighShelf -> a * size(1 - a * w * w, sqrt(a) * w / q) / size(a - w * w, sqrt(a) * w / q)
            EqualizerFilterKind.LowCut -> w * w / size(1 - w * w, w / q)
            EqualizerFilterKind.HighCut -> 1 / size(1 - w * w, w / q)
        }
        return 20 * log10(gain)
    }

    @Test
    fun eachKindAnswersAsItsFormula() {
        for (kind in EqualizerFilterKind.entries) {
            for ((hertz, gain, q) in listOf(Triple(300f, 6f, 0.7f), Triple(2_000f, -9f, 2f), Triple(9_000f, 4f, 1f))) {
                val filter = EqualizerFilter(kind, hertz, gain, q)
                for (at in listOf(40.0, 200.0, 300.0, 1_000.0, 2_000.0, 5_000.0, 12_000.0)) {
                    val wanted = formula(filter, at)
                    if (wanted < -60) continue
                    assertEquals(wanted, measured(EqualizerSettings(filters = listOf(filter)), at), 0.1, "$filter at $at Hz")
                }
            }
        }
    }

    private val profile = """
        # a note
        Preamp: -6.3 dB
        Filter 1: ON LSC Fc 105 Hz Gain 6.5 dB Q 0.70
        Filter 2: ON PK Fc 125 Hz Gain -2.7 dB Q 0.55
        Filter 3: OFF PK Fc 8445 Hz Gain 3.3 dB Q 1.61
        Filter 4: ON HSC Fc 10000 Hz Gain -3.1 dB Q 0.70
        Filter 5: ON HP Fc 20 Hz
        Filter 6: ON None
    """.trimIndent()

    private val byHand = EqualizerSettings(
        preampDb = -6.3f,
        filters = listOf(
            EqualizerFilter(EqualizerFilterKind.LowShelf, 105f, 6.5f, 0.7f),
            EqualizerFilter(EqualizerFilterKind.Peak, 125f, -2.7f, 0.55f),
            EqualizerFilter(EqualizerFilterKind.HighShelf, 10_000f, -3.1f, 0.7f),
            EqualizerFilter(EqualizerFilterKind.LowCut, 20f),
        ),
    )

    @Test
    fun aProfileGivesTheSamplesOfTheSameFiltersByHand() {
        val read = EqualizerSettings.parse(profile)
        assertEquals(byHand, read)
        val one = sine(500.0).also { EqualizerStage(1, rate).apply { set(read) }.apply(it, it.size) }
        val other = sine(500.0).also { EqualizerStage(1, rate).apply { set(byHand) }.apply(it, it.size) }
        assertContentEquals(other, one)
    }

    @Test
    fun theFormsOfRoomEqWizardAreRead() {
        val read = EqualizerSettings.parse(
            "Filter Settings file\r\nRoom EQ V5.19\r\nEqualiser: Generic\r\n" +
                "Filter  1: ON  PK       Fc    1,250 Hz  Gain  -5,5 dB  Q  4,00\r\n" +
                "Filter  2: ON  PK       Fc   63.0 Hz  Gain  2.0 dB  BW Oct 1\r\n" +
                "Filter  3: ON  LS 12dB  Fc     100 Hz  Gain   6.0 dB\r\n",
        )
        assertEquals(EqualizerFilter(EqualizerFilterKind.Peak, 1_250f, -5.5f, 4f), read.filters[0])
        assertEquals(1.414f, read.filters[1].q, 0.001f)
        // An edge at 100 Hz is a middle a little above it, and the steepest slope is a q of 0.7071.
        assertEquals(118.85f, read.filters[2].frequencyHz, 0.1f)
        assertEquals(0.7071f, read.filters[2].q, 0.001f)
    }

    @Test
    fun aLineWithNoFilterHereIsNamed() {
        for (line in listOf("Filter 1: ON NO Fc 50 Hz", "Channel: L", "Convolution: room.wav", "Filter 1: ON PK Fc 50 Hz Gain 3 dB", "Preamp: loud")) {
            val refusal = assertFailsWith<IllegalArgumentException>(line) { EqualizerSettings.parse("Preamp: -1 dB\n$line") }
            assertTrue(line in refusal.message.orEmpty(), refusal.message)
        }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings.parse("just a text") }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings.parse("Filter 1: ON PK Fc 0 Hz Gain 3 dB Q 1") }
    }

    @Test
    fun aGraphicProfileDrawsItsCurve() {
        val points = (0..126).associate { at ->
            val hertz = 20 * 1_000.0.pow(at / 126.0)
            hertz.toFloat() to (-5 + 4 * sin(at / 12.0)).toFloat()
        }
        val text = "GraphicEQ: " + points.entries.joinToString("; ") { "${it.key} ${it.value}" }
        val settings = EqualizerSettings.parse(text)
        assertEquals(EqualizerSettings.graphic(points), settings)
        for ((hertz, gain) in points.entries.filterIndexed { index, _ -> index % 9 == 0 }.filter { it.key in 25f..16_000f }) {
            assertEquals(gain.toDouble(), measured(settings, hertz.toDouble()), 0.3, "at $hertz Hz")
        }
    }

    @Test
    fun theTenBandsAloneAreAsTheyWereAndRunBesideFilters() {
        val bands = EqualizerSettings(List(10) { if (it == 5) 6f else 0f })
        val both = bands.copy(filters = listOf(EqualizerFilter(EqualizerFilterKind.Peak, 1_000f, 3f, 1f)))
        assertEquals(6.0, measured(bands, 1_000.0), 0.05)
        assertEquals(9.0, measured(both, 1_000.0), 0.05)
        assertTrue(EqualizerSettings(filters = listOf(EqualizerFilter(EqualizerFilterKind.Peak, 1_000f))).isFlat)
    }

    @Test
    fun aChangeOfTheFiltersNeverClicks() {
        val stage = EqualizerStage(1, rate)
        val samples = sine(200.0, rate * 2)
        val steps = listOf(
            byHand, EqualizerSettings.Flat, EqualizerSettings(filters = byHand.filters.take(1)), byHand.copy(gainsDb = List(10) { 3f }),
            EqualizerSettings(filters = List(64) { EqualizerFilter(EqualizerFilterKind.Peak, 100f + it * 100, 1f, 5f) }), byHand,
        )
        val piece = rate / 4
        for ((at, settings) in steps.withIndex()) {
            stage.set(settings)
            val part = samples.copyOfRange(at * piece, (at + 1) * piece)
            stage.apply(part, piece)
            part.copyInto(samples, at * piece)
        }
        val end = steps.size * piece
        // The sine itself steps by 0.0026, and by up to four times that where it is raised.
        val steepest = (1 until end).maxOf { abs(samples[it] - samples[it - 1]) }
        assertTrue(steepest < 0.012, "a change jumped by $steepest in one frame")
    }

    @Test
    fun aSoundThatCannotHoldAFrequencyLeavesItsFilterOut() {
        val stage = EqualizerStage(1, 16_000)
        val samples = sine(500.0)
        stage.set(EqualizerSettings(filters = listOf(EqualizerFilter(EqualizerFilterKind.HighCut, 12_000f), EqualizerFilter(EqualizerFilterKind.Peak, 9_000f, 12f))))
        stage.apply(samples, rate)
        assertContentEquals(sine(500.0), samples)
    }

    @Test
    fun wrongValuesAreRefused() {
        assertFailsWith<IllegalArgumentException> { EqualizerFilter(EqualizerFilterKind.Peak, 0f) }
        assertFailsWith<IllegalArgumentException> { EqualizerFilter(EqualizerFilterKind.Peak, 1_000f, 41f) }
        assertFailsWith<IllegalArgumentException> { EqualizerFilter(EqualizerFilterKind.Peak, 1_000f, q = Float.NaN) }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings(filters = List(65) { EqualizerFilter(EqualizerFilterKind.Peak, 1_000f) }) }
        assertFailsWith<IllegalArgumentException> { EqualizerSettings.graphic(emptyMap()) }
    }
}
