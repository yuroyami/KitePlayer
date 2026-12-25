package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.RED_SHARE_LIMIT
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.drawComposedFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.BarBank
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Bars
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Bars: the spectrum as flat columns edge to edge, each with two darker and slower memories behind it. */
class BarsTest {

    init { useSkiaGraphics() }

    private fun frameOf(step: Int, bands: FloatArray, delta: Float = 1f / 60f): SpectrumFrame =
        SpectrumFrame(ptsMicros = (step * delta * 1_000_000).toLong(), bands = bands, peaks = bands, scope = FloatArray(64),
            level = bands.average().toFloat(), bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)

    private fun oneBand(index: Int, value: Float) = FloatArray(BANDS).also { it[index] = value }

    private fun Bars.tallest(): Int = (0 until columns).maxBy { levelOf(it) }

    private fun pixelsOf(bitmap: ImageBitmap): IntArray = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }

    @Test
    fun theColumnCountFollowsTheView() {
        assertEquals(24, Bars.columnCount(16f / 9f))
        assertEquals(18, Bars.columnCount(1f))
        assertEquals(12, Bars.columnCount(9f / 16f))
    }

    @Test
    fun oneBandLandsInPitchOrder() {
        var last = -1
        for (band in listOf(0, 8, 19, 30, BANDS - 1)) {
            val bars = Bars()
            RenderHarness.forEachFrameOf(bars, 160, 90, 20, VizPalette.Prism, source = { step -> frameOf(step, oneBand(band, 0.9f)) }) { _, _ -> }
            val lit = (0 until bars.columns).filter { bars.levelOf(it) > 0.01f }
            assertTrue(lit.size in 1..2, "band $band lit columns $lit")
            assertTrue(lit.first() >= last, "band $band sits right of the band before it")
            last = lit.first()
        }
        assertEquals(23, last, "the top band is the last column")
    }

    @Test
    fun aColumnRisesInATenthOfASecondAndFallsAlikeAtEveryRate() {
        val read = HashMap<Int, Float>()
        for (rate in listOf(30, 60, 120)) {
            val delta = 1f / rate
            val bars = Bars()
            var early = 0f
            var start = 0f
            var after = 0f
            val on = rate / 2
            RenderHarness.forEachFrameOf(bars, 160, 90, on + (rate * 0.3f).roundToInt(), VizPalette.Prism, delta = delta,
                source = { step -> frameOf(step, if (step < on) oneBand(20, 0.9f) else FloatArray(BANDS), delta = delta) }) { _, step ->
                val now = bars.levelOf(bars.tallest())
                if (step == rate / 10) early = now
                if (step == on - 1) start = now
                after = now
            }
            assertTrue(start > 0.5f, "the column stands at $rate Hz, had $start")
            assertTrue(early > start * 0.85f, "the column is up after a tenth of a second at $rate Hz: $early of $start")
            assertEquals(start * exp(-0.3f / Bars.FALL_SECONDS), after, 0.01f, "the fall at $rate Hz")
            read[rate] = after
        }
        println("bars: level 0.3 s after the tone at 30, 60 and 120 Hz: $read")
        assertEquals(read.getValue(60), read.getValue(30), 0.005f)
        assertEquals(read.getValue(60), read.getValue(120), 0.005f)
    }

    @Test
    fun theMemoriesFallSlowerThanTheColumnAndNeverSinkBelowIt() {
        val bars = Bars()
        var column = 0
        var top = 0f
        RenderHarness.forEachFrameOf(bars, 160, 90, 240, VizPalette.Prism,
            source = { step -> frameOf(step, if (step < 30) oneBand(20, 0.9f) else FloatArray(BANDS)) }) { _, step ->
            for (index in 0 until bars.columns) {
                assertTrue(bars.recentOf(index) >= bars.levelOf(index), "the near memory is under its column at step $step")
                assertTrue(bars.olderOf(index) >= bars.recentOf(index), "the far memory is under the near one at step $step")
            }
            if (step == 29) {
                column = bars.tallest()
                top = bars.levelOf(column)
            }
            // Half a second after the tone the column is down and the two memories still stand apart.
            if (step == 59) {
                assertTrue(bars.levelOf(column) < 0.1f * top, "the column is down, had ${bars.levelOf(column)}")
                assertTrue(bars.recentOf(column) > bars.levelOf(column) + 0.2f, "the near memory stands, had ${bars.recentOf(column)}")
                assertTrue(bars.olderOf(column) > bars.recentOf(column) + 0.1f, "the far memory stands, had ${bars.olderOf(column)}")
            }
        }
        assertTrue(bars.olderOf(column) < 0.01f, "both memories end, had ${bars.olderOf(column)}")
    }

    /** A sound that pulses fast would make a column flash, so the column waits near its top instead. */
    @Test
    fun aColumnRisesAtMostThreeTimesInAnySecond() {
        for (pulses in 2..10) {
            val drawing = Bars()
            var tall = 0
            var low = 1f
            var high = 0f
            var up = false
            val rises = ArrayList<Float>()
            val pulse = { step: Int -> frameOf(step, oneBand(3, if (step * pulses / 60f % 1f < 0.5f) 0.9f else 0f)) }
            RenderHarness.forEachFrameOf(drawing, 160, 90, 360, VizPalette.Artist, pulse) { _, step ->
                if (step == 4) tall = drawing.tallest()
                val level = drawing.levelOf(tall)
                if (up) { high = maxOf(high, level); if (level < high - Bars.TURN) { up = false; low = level } }
                else { low = minOf(low, level); if (level > low + Bars.TURN) { up = true; high = level; rises += step / 60f } }
            }
            val most = rises.maxOf { first -> rises.count { it >= first && it < first + 0.999f } }
            println("bars: $pulses pulses a second give $most rises in the busiest second")
            assertTrue(most <= 3, "$pulses pulses a second made a column rise $most times in a second")
            if (pulses <= 3) assertTrue(most >= pulses, "$pulses pulses a second should all show, showed $most")
        }
    }

    @Test
    fun aHitWidensItsColumnAndTheNeighboursGiveWay() {
        val bars = Bars()
        val widths = ArrayList<FloatArray>()
        RenderHarness.forEachFrameOf(bars, 320, 180, 120, VizPalette.Prism,
            source = { step -> frameOf(step, if (step in 20 until 80) oneBand(20, 0.9f) else FloatArray(BANDS)) }) { _, _ ->
            widths += FloatArray(bars.columns) { bars.widthOf(it) }
        }
        val rest = 1f / bars.columns
        val widest = widths.flatMap { it.toList() }.max()
        val hit = widths.first { widest in it.toList() }
        println("bars: a hit widens its column from $rest to $widest of the row")
        assertTrue(widest > rest * 1.25f, "the column widens, had $widest")
        assertTrue(hit.min() < rest, "a neighbour gives way, had ${hit.min()}")
        for (row in widths) assertEquals(1f, row.sum(), 1e-4f, "the row fills the width")
        assertTrue(widths[79].max() < rest * 1.02f, "a held tone goes back to its width, had ${widths[79].max()}")
    }

    @Test
    fun noLineShowsBetweenTwoColumns() {
        for ((width, height) in listOf(320 to 180, 333 to 187, 161 to 91, 97 to 175)) {
            val bars = Bars()
            RenderHarness.forEachFrame(bars, width, height, 150, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
                if (step < 60 || step % 10 != 0) return@forEachFrame
                // Every column stands on the bottom row, so the row holds one run of pixels for each.
                val row = pixelsOf(bitmap).copyOfRange((height - 1) * width, height * width)
                val runs = 1 + (1 until width).count { row[it] != row[it - 1] }
                assertEquals(bars.columns, runs, "${width}x$height at step $step")
            }
        }
    }

    @Test
    fun aPauseHoldsThePictureAndSilenceLetsItSettle() {
        val bars = Bars()
        val scope = CanvasDrawScope()
        val image = ImageBitmap(160, 90)
        var time = 0f
        fun draw(frame: SpectrumFrame): IntArray {
            time += 1f / 60f
            val state = VizRenderState(frame, time, 1f / 60f, VizPalette.Artist, time, null)
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(160f, 90f)) { drawComposedFrame(bars, state, null) }
            return pixelsOf(image)
        }
        var last = frameOf(0, FloatArray(BANDS))
        for (step in 0 until 40) {
            last = frameOf(step, FloatArray(BANDS) { if (step % 20 < 6) 0.8f else 0.2f })
            draw(last)
        }
        val held = last.withPulseHeld().withEvents(held = true)
        val first = draw(held)
        repeat(30) { assertContentEquals(first, draw(held), "a pause moved the picture") }
        repeat(240) { draw(frameOf(41 + it, FloatArray(BANDS))) }
        val still = draw(frameOf(300, FloatArray(BANDS)))
        repeat(30) { assertContentEquals(still, draw(frameOf(301 + it, FloatArray(BANDS))), "silence moved the picture") }
    }

    @Test
    fun aRotationDuringAFallKeepsTheFall() {
        val bars = Bars()
        val scope = CanvasDrawScope()
        var size = Size(160f, 90f)
        var image = ImageBitmap(160, 90)
        var before = 0f
        for (step in 0 until 40) {
            if (step == 33) {
                before = bars.levelOf(bars.tallest())
                size = Size(90f, 160f)
                image = ImageBitmap(90, 160)
            }
            val frame = frameOf(step, if (step < 30) FloatArray(BANDS) { 0.7f } else FloatArray(BANDS))
            val state = VizRenderState(frame, (step + 1) / 60f, 1f / 60f, VizPalette.Prism, (step + 1) / 60f, null)
            val target = image
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(target), size) { drawComposedFrame(bars, state, null) }
        }
        val after = bars.levelOf(bars.tallest())
        assertEquals(12, bars.columns, "the tall view has 12 columns")
        assertTrue(after > 0.05f && after < before, "the fall carries on through the rotation: $before then $after")
    }

    @Test
    fun aOnePixelViewDraws() {
        val bars = Bars()
        RenderHarness.forEachFrame(bars, 1, 1, 30, VizPalette.Artist, RenderHarness.Song.Lively) { _, _ -> }
        assertEquals(18, bars.columns)
    }

    @Test
    fun sensitivityRaisesEveryColumnAndSilenceIsExactlyZero() {
        val frame = frameOf(0, FloatArray(BANDS) { 0.02f + it / 80f })
        var previous = FloatArray(BANDS)
        for (db in listOf(-12f, -6f, 0f, 3f, 6f, 12f)) {
            val bank = BarBank()
            bank.update(frame, db, 0.7f, 0.8f)
            for (index in 0 until BANDS) assertTrue(bank.heights[index] >= previous[index], "band $index fell as the gain rose to $db dB")
            for (index in 0 until BANDS) assertTrue(bank.peaks[index] >= bank.heights[index], "peak under its body")
            previous = bank.heights.copyOf()
        }
        val silent = BarBank()
        silent.update(frameOf(0, FloatArray(BANDS)), 12f, 1f, 0.8f)
        assertTrue(silent.heights.all { it == 0f }, "silence stands at zero")
    }

    /** Every palette that an app can choose, with the own look of Bars where the Artist palette stands. */
    private val looks: List<VizPalette> get() = VizPalette.entries.filter { it !== VizPalette.Artist } + Bars().artistLook.palette

    /** The column at [position] and its two memories, the nearer one first. */
    private fun coloursAt(palette: VizPalette, position: Float) = Bars.columnColour(palette, position).let { column ->
        listOf(column, Bars.recentColour(column), Bars.olderColour(column))
    }

    @Test
    fun noColourHoldsSaturatedRedInAnyPalette() {
        var worst = 0f
        for (palette in looks) for (step in 0..60) for (colour in coloursAt(palette, step / 60f)) {
            val share = redShare(colour)
            worst = maxOf(worst, share)
            assertTrue(share <= RED_SHARE_LIMIT, "${palette.name} holds $share red at ${step / 60f}")
        }
        println("bars: the most red share in any palette $worst")
    }

    @Test
    fun aColumnStandsClearOfItsMemoriesInEveryPalette() {
        var nearest = Float.MAX_VALUE
        for (palette in looks) for (step in 0..60) {
            val (column, recent, older) = coloursAt(palette, step / 60f).map { it.toOklab().lightness }
            nearest = minOf(nearest, column - recent, recent - older)
            assertTrue(column - recent > 0.15f && recent - older > 0.08f, "${palette.name} at ${step / 60f}: $column, $recent, $older")
        }
        println("bars: a column and its memories stand at least $nearest of lightness apart")
    }

    @Test
    fun aGreyPaletteStaysGrey() {
        for (step in 0..60) for (colour in coloursAt(VizPalette.Mono, step / 60f)) {
            assertTrue(colour.toOklab().chroma < 0.05f, "Mono at ${step / 60f} has chroma ${colour.toOklab().chroma}")
        }
    }

    @Test
    fun theFormsMoveTheWidthsOverSeveralCycles() {
        val bars = Bars()
        val first = ArrayList<Float>()
        // One steady level, so only the form moves the widths.
        RenderHarness.forEachFrameOf(bars, 160, 90, 700, VizPalette.Prism, source = { step -> frameOf(step, FloatArray(BANDS) { 0.4f }) }) { _, step ->
            if (step == 60) bars.morphTo(Bars.DEEP)
            if (step >= 60) first += bars.widthOf(0) * bars.columns
        }
        println("bars: the first column from ${first.first()} to ${first.last()} of an even width")
        assertEquals(1f, first.first(), 0.02f, "the Even form")
        assertTrue(first.last() > 1.35f, "the Deep form widens the bass, had ${first.last()}")
        assertTrue(abs(first[30] - first.first()) < 0.15f, "the morph takes longer than half a second")
        assertEquals(Bars.FORMS[Bars.DEEP], bars.forms.form)
    }

    @Test
    fun aBirthSendsOneWaveThroughTheRow() {
        val bars = Bars()
        val widest = ArrayList<Pair<Int, Float>>()
        RenderHarness.forEachFrameOf(bars, 160, 90, 600, VizPalette.Prism, source = { step -> frameOf(step, FloatArray(BANDS) { 0.4f }) }) { _, step ->
            if (step == 60) bars.birth()
            if (step >= 60) (0 until bars.columns).maxBy { bars.widthOf(it) }.let { widest += it to bars.widthOf(it) * bars.columns }
        }
        // The music may send a wave of its own later, so the reading ends where the row is even again.
        val rises = widest.indexOfFirst { it.second > 1.15f }
        val even = widest.drop(rises).indexOfFirst { it.second < 1.02f }
        assertTrue(rises >= 0 && even > 0, "the wave comes and the row is even again")
        val crest = widest.drop(rises).take(even).filter { it.second > 1.15f }.map { it.first }
        assertTrue(crest.toSet().size > bars.columns / 2, "the wave crosses the row, was at ${crest.distinct()}")
        val steps = crest.zipWithNext { a, b -> b - a }
        assertTrue(steps.all { it >= 0 } || steps.all { it <= 0 }, "the wave runs one way")
    }

    @Test
    fun theControlsAreTheOnesThatStillApply() {
        assertEquals(listOf("Sensitivity (dB)", "Frequency balance", "Height curve"), Bars().params.map { it.name })
    }

    @Test
    fun noHitDriverDeclaresTheCamera() {
        val hits = setOf(VizDriver.LowHit, VizDriver.BodyHit, VizDriver.HighHit, VizDriver.Onset)
        val offending = assertNotNull(Bars().mapping).drives.filter { it.driver in hits && it.property == VizProperty.Camera }
        assertTrue(offending.isEmpty(), "no hit may move the camera, had $offending")
    }

    private companion object {
        const val BANDS = BAND_COUNT
    }
}
