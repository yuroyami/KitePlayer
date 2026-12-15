package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.drawComposedFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.BarBank
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Bars
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Bars: the spectrum as flat ink columns on paper, each with a held peak mark. */
class BarsTest {

    init { useSkiaGraphics() }

    private fun frameOf(step: Int, bands: FloatArray, peaks: FloatArray = bands, delta: Float = 1f / 60f): SpectrumFrame =
        SpectrumFrame(ptsMicros = (step * delta * 1_000_000).toLong(), bands = bands, peaks = peaks, scope = FloatArray(64),
            level = bands.average().toFloat(), bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)

    private fun oneBand(index: Int, value: Float) = FloatArray(BANDS).also { it[index] = value }

    @Test
    fun theColumnCountFollowsTheView() {
        assertEquals(32, Bars.columnCount(1920f, 1080f, 16f / 9f))
        assertEquals(32, Bars.columnCount(500f, 500f, 1f))
        assertEquals(22, Bars.columnCount(1080f, 1920f, 9f / 16f))
        assertEquals(6, Bars.columnCount(20f, 40f, 0.5f), "a tiny tile fits three pixels a column")
        assertEquals(1, Bars.columnCount(1f, 1f, 1f))
    }

    @Test
    fun oneBandLandsInOneColumnInPitchOrder() {
        var last = -1
        for (band in listOf(0, 10, 23, 36, 47)) {
            val bars = Bars()
            RenderHarness.forEachFrameOf(bars, 160, 90, 10, VizPalette.Prism, source = { step -> frameOf(step, oneBand(band, 0.9f)) }) { _, _ -> }
            val lit = (0 until bars.columns).filter { bars.bodyOf(it) > 0.01f }
            assertTrue(lit.size in 1..2, "band $band lit columns $lit")
            assertTrue(lit.first() >= last, "band $band sits right of the band before it")
            last = lit.first()
        }
        assertEquals(31, last, "the top band is the last column")
    }

    @Test
    fun aColumnRisesAtOnceAndFallsWithATimeConstantOf018Seconds() {
        val read = HashMap<Int, Float>()
        for (rate in listOf(30, 60, 120)) {
            val delta = 1f / rate
            val bars = Bars()
            var start = 0f
            var after = 0f
            val on = rate / 2
            RenderHarness.forEachFrameOf(bars, 160, 90, on + (rate * 0.3f).roundToInt(), VizPalette.Prism, delta = delta,
                source = { step -> frameOf(step, if (step < on) oneBand(20, 0.9f) else FloatArray(BANDS), delta = delta) }) { _, step ->
                val column = (0 until bars.columns).maxBy { bars.bodyOf(it) }
                if (step == on - 1) start = bars.bodyOf(column)
                after = bars.bodyOf(column)
            }
            assertTrue(start > 0.5f, "the column stands at once at $rate Hz, had $start")
            val expected = start * exp(-0.3f / 0.18f)
            assertEquals(expected, after, 0.01f, "the fall at $rate Hz")
            read[rate] = after
        }
        println("bars: body 0.3 s after the tone at 30, 60 and 120 Hz: $read")
        assertEquals(read.getValue(60), read.getValue(30), 0.005f)
        assertEquals(read.getValue(60), read.getValue(120), 0.005f)
    }

    @Test
    fun aMarkHoldsThenGlidesAndNeverSinksBelowItsBody() {
        val bars = Bars()
        val marks = ArrayList<Float>()
        var column = 0
        RenderHarness.forEachFrameOf(bars, 160, 90, 90, VizPalette.Prism,
            source = { step -> frameOf(step, if (step < 30) oneBand(20, 0.9f) else FloatArray(BANDS)) }) { _, step ->
            for (index in 0 until bars.columns) assertTrue(bars.markOf(index) >= bars.bodyOf(index) - 1e-6f, "mark under its body at step $step")
            if (step == 29) column = (0 until bars.columns).maxBy { bars.bodyOf(it) }
            if (step >= 29) marks += bars.markOf(column)
        }
        // The hold is 0.115 s, six frames; the glide then takes 0.62 of the height a second.
        assertEquals(marks[0], marks[6], 1e-6f, "the mark holds for 0.115 s")
        val glide = (marks[20] - marks[30]) / (10f / 60f)
        assertEquals(0.62f, glide, 0.02f, "the glide speed")
    }

    @Test
    fun aRepeatedDrawNeverMovesAMark() {
        val bars = Bars()
        val image = ImageBitmap(160, 90)
        val scope = CanvasDrawScope()
        val bands = oneBand(20, 0.9f)
        for (step in 0 until 60) {
            val frame = frameOf(step, if (step < 30) bands else FloatArray(BANDS))
            val state = VizRenderState(frame, (step + 1) / 60f, 1f / 60f, VizPalette.Prism, (step + 1) / 60f, null)
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(160f, 90f)) { drawComposedFrame(bars, state, null) }
            val held = FloatArray(bars.columns) { bars.markOf(it) }
            val again = VizRenderState(frame, (step + 1) / 60f, 0f, VizPalette.Prism, (step + 1) / 60f, null)
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(160f, 90f)) { drawComposedFrame(bars, again, null) }
            for (index in held.indices) assertEquals(held[index], bars.markOf(index), "a redraw moved mark $index at step $step")
        }
    }

    @Test
    fun aRotationDuringADecayKeepsTheDecay() {
        val bars = Bars()
        val scope = CanvasDrawScope()
        var size = Size(160f, 90f)
        var image = ImageBitmap(160, 90)
        var before = 0f
        for (step in 0 until 50) {
            if (step == 35) {
                before = (0 until bars.columns).maxOf { bars.bodyOf(it) }
                size = Size(90f, 160f)
                image = ImageBitmap(90, 160)
            }
            val frame = frameOf(step, if (step < 30) FloatArray(BANDS) { 0.7f } else FloatArray(BANDS))
            val state = VizRenderState(frame, (step + 1) / 60f, 1f / 60f, VizPalette.Prism, (step + 1) / 60f, null)
            val target = image
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(target), size) { drawComposedFrame(bars, state, null) }
        }
        val after = (0 until bars.columns).maxOf { bars.bodyOf(it) }
        println("bars: rotated with ${bars.columns} columns, body $before then $after")
        assertEquals(22, bars.columns, "the tall view has 22 columns")
        assertTrue(after > 0.05f && after < before, "the decay carries on through the rotation: $before then $after")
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

    @Test
    fun silenceLeavesBlankPaperAndOneBaseline() {
        val bars = Bars()
        var pixels = IntArray(0)
        RenderHarness.forEachFrame(bars, 161, 91, 120, VizPalette.Artist, RenderHarness.Song.Silence) { bitmap, step ->
            if (step != 119) return@forEachFrame
            pixels = IntArray(161 * 91).also { bitmap.readPixels(it) }
        }
        val paper = Bars.PAPER.toArgb() and 0xFFFFFF
        val baseline = (Bars.BASELINE * 91).roundToInt()
        for (y in 0 until 91) for (x in 0 until 161) {
            val pixel = pixels[y * 161 + x] and 0xFFFFFF
            if (y == baseline && x in 7..153) assertTrue(luma(pixel) < 0.1f, "the baseline at $x")
            else if (y != baseline) assertTrue(near(pixel, paper), "paper at $x, $y had ${Integer.toHexString(pixel)}")
        }
    }

    @Test
    fun theBaselineIsCleanAtOddSizesAndTheTopRowStaysPaper() {
        for ((width, height) in listOf(97 to 55, 161 to 91, 333 to 187, 55 to 97)) {
            val bars = Bars()
            var pixels = IntArray(0)
            RenderHarness.forEachFrame(bars, width, height, 90, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
                if (step == 89) pixels = IntArray(width * height).also { bitmap.readPixels(it) }
            }
            val paper = Bars.PAPER.toArgb() and 0xFFFFFF
            val baseline = (Bars.BASELINE * height).roundToInt()
            val from = (Bars.MARGIN * width).roundToInt() + 2
            val to = ((Bars.MARGIN + Bars.SPAN) * width).roundToInt() - 3
            for (x in from..to) assertTrue(luma(pixels[baseline * width + x] and 0xFFFFFF) < 0.1f, "${width}x$height baseline gap at $x")
            for (x in 0 until width) assertTrue(near(pixels[x] and 0xFFFFFF, paper), "${width}x$height stray pixel on the top row at $x")
            for (y in baseline + 2 until height) for (x in 0 until width) assertTrue(near(pixels[y * width + x] and 0xFFFFFF, paper), "${width}x$height ink under the baseline at $x, $y")
        }
    }

    @Test
    fun aOnePixelViewDrawsOneSampleAndNoMark() {
        val bars = Bars()
        RenderHarness.forEachFrame(bars, 1, 1, 30, VizPalette.Artist, RenderHarness.Song.Lively) { _, _ -> }
        assertEquals(1, bars.columns)
    }

    @Test
    fun quieterMusicPutsDownLessInkAndDrumsDoNotSaturate() {
        val loud = inkShare(RenderHarness.Song.Lively)
        val calm = inkShare(RenderHarness.Song.Calm)
        println("bars: ink share ${loud.first} on drums, ${calm.first} on a pad; columns over 0.95 on drums ${loud.second}")
        assertTrue(calm.first < loud.first, "a quieter passage puts down less ink: ${calm.first} against ${loud.first}")
        assertTrue(loud.second < 0.5f, "not every column saturates on ordinary drums, had ${loud.second}")
    }

    private fun inkShare(song: RenderHarness.Song): Pair<Float, Float> {
        val bars = Bars()
        var ink = 0f
        var full = 0f
        var count = 0
        RenderHarness.forEachFrame(bars, 160, 90, 240, VizPalette.Artist, song) { bitmap, step ->
            if (step < 120 || step % 10 != 0) return@forEachFrame
            val pixels = IntArray(160 * 90).also { bitmap.readPixels(it) }
            ink += pixels.count { luma(it and 0xFFFFFF) < 0.1f } / pixels.size.toFloat()
            full += (0 until bars.columns).count { bars.bodyOf(it) > 0.95f } / bars.columns.toFloat()
            count++
        }
        return ink / count to full / count
    }

    @Test
    fun thePaperStaysClearOfSaturatedRedInEveryPalette() {
        assertTrue(Bars.redShare(Bars.PAPER) <= Bars.RED_SHARE_LIMIT, "the print's own paper")
        for (palette in VizPalette.entries) {
            val paper = Bars.printSafe(palette.mid)
            assertTrue(Bars.redShare(paper) <= Bars.RED_SHARE_LIMIT, "${palette.name} paper holds ${Bars.redShare(paper)} red")
        }
        // Lighting keeps the share, so the guard dimming the paper cannot make it redder.
        assertEquals(Bars.redShare(Bars.PAPER), Bars.redShare(Bars.lit(Bars.PAPER, 0.4f)), 0.01f)
    }

    @Test
    fun aManualPaletteMapsPaperInkAndMarks() {
        val prism = RenderHarness.render(Bars(), 160, 90, 120, VizPalette.Prism, RenderHarness.Song.Lively)
        val fire = RenderHarness.render(Bars(), 160, 90, 120, VizPalette.Fire, RenderHarness.Song.Lively)
        val difference = meanDifference(prism, fire)
        println("bars: Prism against Fire $difference")
        assertTrue(difference > 0.03f, "the palette colours the paper, had $difference")
        // The ink contrasts with the paper in every palette.
        for (palette in VizPalette.entries + VizPalette.Artist) {
            val image = RenderHarness.render(Bars(), 160, 90, 1, palette, RenderHarness.Song.Silence)
            val paper = luma(image.getRGB(80, 10) and 0xFFFFFF)
            val ink = luma(image.getRGB(80, (Bars.BASELINE * 90).roundToInt()) and 0xFFFFFF)
            assertTrue(abs(paper - ink) > 0.25f, "${palette.name}: paper $paper against ink $ink")
        }
    }

    @Test
    fun theDarkInversionPutsPaleInkOnDarkPaper() {
        val bars = Bars()
        bars.params.first { it.name == "Dark paper" }.value = 1f
        val image = RenderHarness.render(bars, 160, 90, 1, VizPalette.Artist, RenderHarness.Song.Silence)
        val paper = luma(image.getRGB(80, 10) and 0xFFFFFF)
        val ink = luma(image.getRGB(80, (Bars.BASELINE * 90).roundToInt()) and 0xFFFFFF)
        assertTrue(paper < 0.15f && ink > paper + 0.25f, "dark paper $paper under ink $ink")
    }

    @Test
    fun theFormsMoveTheGutterOverSeveralCycles() {
        val bars = Bars()
        val gutters = ArrayList<Float>()
        RenderHarness.forEachFrame(bars, 160, 90, 600, VizPalette.Prism, RenderHarness.Song.Lively) { _, step ->
            if (step == 10) bars.morphTo(Bars.OPEN)
            if (step >= 10) gutters += bars.gutter
        }
        println("bars: gutter from ${gutters.first()} to ${gutters.last()}, form ${bars.forms.form}")
        assertTrue(gutters.first() < 0.32f && gutters.last() > 0.36f, "the gutter widens from Tight to Open")
        assertTrue(gutters.zipWithNext().all { (a, b) -> b >= a - 1e-6f }, "the gutter moves one way")
        assertTrue(abs(gutters[30] - gutters.first()) < 0.03f, "the morph takes longer than half a second")
        assertTrue(Bars.FORMS.contains(bars.forms.form))
    }

    @Test
    fun theControlsAreTheOnesThatStillApply() {
        assertEquals(
            listOf("Bar width", "Sensitivity (dB)", "Frequency balance", "Height curve", "Peak marks", "Dark paper"),
            Bars().params.map { it.name },
        )
    }

    @Test
    fun noHitDriverDeclaresTheCamera() {
        val hits = setOf(VizDriver.LowHit, VizDriver.BodyHit, VizDriver.HighHit, VizDriver.Onset)
        val offending = assertNotNull(Bars().mapping).drives.filter { it.driver in hits && it.property == VizProperty.Camera }
        assertTrue(offending.isEmpty(), "no hit may move the camera, had $offending")
    }

    private fun near(a: Int, b: Int, tolerance: Int = 6): Boolean =
        abs((a shr 16 and 255) - (b shr 16 and 255)) <= tolerance &&
            abs((a shr 8 and 255) - (b shr 8 and 255)) <= tolerance &&
            abs((a and 255) - (b and 255)) <= tolerance

    private fun meanDifference(a: BufferedImage, b: BufferedImage): Float {
        var total = 0L
        for (y in 0 until a.height) for (x in 0 until a.width) {
            val p = a.getRGB(x, y)
            val q = b.getRGB(x, y)
            total += abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)) + abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)) + abs((p and 0xFF) - (q and 0xFF))
        }
        return total / (a.width * a.height * 3f * 255f)
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

    private companion object {
        const val BANDS = 48
    }
}
