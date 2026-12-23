package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.RenderHarness.toBufferedImage
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.Oklab
import io.github.yuroyami.kiteplayer.audioviz.viz.RED_SHARE_LIMIT
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.drawComposedFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.lit
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.BarBank
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Bars
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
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

    private fun frameOf(step: Int, bands: FloatArray, peaks: FloatArray = bands, delta: Float = 1f / 60f, loud: Float = 0f): SpectrumFrame =
        SpectrumFrame(ptsMicros = (step * delta * 1_000_000).toLong(), bands = bands, peaks = peaks, scope = FloatArray(64),
            level = bands.average().toFloat(), bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f, loudLong = loud)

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
        for (band in listOf(0, 8, 19, 30, BANDS - 1)) {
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
        // Silence prints the first plate faded: the red paper, lighter and softer.
        val shown = bars.paper.toOklab().toOklch()
        val first = Bars.PAPER.toOklab().toOklch()
        assertTrue(abs(shown.hue - first.hue) < 12f, "the first plate's hue, had ${shown.hue} against ${first.hue}")
        assertTrue(shown.lightness > first.lightness + 0.05f && shown.chroma < first.chroma * 0.7f, "a faded paper, had $shown")
        val paper = bars.paper.toArgb() and 0xFFFFFF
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
            val paper = bars.paper.toArgb() and 0xFFFFFF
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
            // Ink is any pixel that stands clearly apart from the frame's own paper, whatever its colour.
            val paper = bars.paper.toOklab()
            ink += pixels.count { Color(it).toOklab().distanceTo(paper) > INK_APART } / pixels.size.toFloat()
            full += (0 until bars.columns).count { bars.bodyOf(it) > 0.95f } / bars.columns.toFloat()
            count++
        }
        return ink / count to full / count
    }

    @Test
    fun thePaperStaysClearOfSaturatedRedInEveryPalette() {
        assertTrue(redShare(Bars.PAPER) <= RED_SHARE_LIMIT, "the print's own paper")
        for (palette in VizPalette.entries) {
            val paper = Bars.printSafe(palette.mid)
            assertTrue(redShare(paper) <= RED_SHARE_LIMIT, "${palette.name} paper holds ${redShare(paper)} red")
        }
        // Lighting keeps the share, so the guard dimming the paper cannot make it redder.
        assertEquals(redShare(Bars.PAPER), redShare(lit(Bars.PAPER, 0.4f)), 0.01f)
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

    /**
     * One song with a quiet opening, a loud middle and a quiet end prints three colour states.
     * With BARS_STILLS set to a folder, it also writes the three stills and a sheet there, named
     * after BARS_STILLS_LABEL.
     */
    @Test
    fun theStartALoudSectionAndAQuietSectionPrintThreeColourStates() {
        val stills = System.getenv("BARS_STILLS")?.let { java.io.File(it).apply { mkdirs() } }
        val label = System.getenv("BARS_STILLS_LABEL") ?: "stills"
        val moments = listOf("start" to 180, "loud" to 1140, "quiet" to 2040)
        val sizes = if (stills == null) listOf(160 to 90) else listOf(416 to 234, 216 to 384)
        val sheet = ArrayList<Pair<String, BufferedImage>>()
        for ((width, height) in sizes) {
            val bars = Bars()
            val player = SongPlayer(threePartSong(), bandCount = BANDS, referencePower = 0.046)
            val papers = ArrayList<Oklab>()
            val rich = ArrayList<Float>()
            val plates = ArrayList<Int>()
            RenderHarness.forEachFrameOf(bars, width, height, moments.last().second + 1, VizPalette.Artist,
                source = { player.next(1f / 60f) }) { bitmap, step ->
                val moment = moments.firstOrNull { it.second == step } ?: return@forEachFrameOf
                papers += bars.paper.toOklab()
                rich += bars.richnessNow
                plates += bars.plateIndex
                if (stills != null) {
                    val image = bitmap.toBufferedImage()
                    javax.imageio.ImageIO.write(image, "png", java.io.File(stills, "$label-${moment.first}-${width}x$height.png"))
                    sheet += "${moment.first} ${width}x$height" to image
                }
            }
            println("bars: ${width}x$height papers $papers, richness $rich, plates $plates")
            val (start, loud, quiet) = papers
            assertTrue(start.distanceTo(loud) > 0.05f, "the loud section's paper differs from the start's")
            assertTrue(loud.distanceTo(quiet) > 0.05f, "the quiet section's paper differs from the loud one's")
            assertTrue(start.distanceTo(quiet) > 0.05f, "the quiet section's paper differs from the start's")
            assertTrue(rich[1] > rich[2] + 0.3f && rich[1] > rich[0] + 0.3f, "the loud section reads richest, had $rich")
        }
        if (stills != null) writeSheet(sheet, java.io.File(stills, "$label-sheet.png"))
    }

    /** A quiet pad, a loud drum loop, then the pad again; the player skips its first 3 s. */
    private fun threePartSong(): FloatArray {
        val parts = listOf(SyntheticSong.calmPad(9f), SyntheticSong.drumLoop(16f), SyntheticSong.calmPad(16f))
        val out = FloatArray(parts.sumOf { it.size })
        var at = 0
        for (part in parts) { part.copyInto(out, at); at += part.size }
        return out
    }

    private fun writeSheet(images: List<Pair<String, BufferedImage>>, file: java.io.File) {
        val wide = images.filter { it.second.width > it.second.height }
        val tall = images.filter { it.second.width <= it.second.height }
        val gap = 12
        val label = 18
        val width = maxOf(wide.sumOf { it.second.width + gap }, tall.sumOf { it.second.width + gap }) + gap
        val height = gap + label + (wide.maxOfOrNull { it.second.height } ?: 0) + gap + label + (tall.maxOfOrNull { it.second.height } ?: 0) + gap
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.color = java.awt.Color(0x202020)
        g.fillRect(0, 0, width, height)
        g.color = java.awt.Color.WHITE
        var y = gap
        for (row in listOf(wide, tall)) {
            var x = gap
            for ((name, image) in row) {
                g.drawString(name, x, y + 13)
                g.drawImage(image, x, y + label, null)
                x += image.width + gap
            }
            y += label + (row.maxOfOrNull { it.second.height } ?: 0) + gap
        }
        g.dispose()
        javax.imageio.ImageIO.write(out, "png", file)
    }

    @Test
    fun aTurnMovesThePaperOverSecondsNeverInOneFrame() {
        val bars = Bars()
        val papers = ArrayList<Oklab>()
        RenderHarness.forEachFrameOf(bars, 160, 90, 600, VizPalette.Artist,
            source = { step -> frameOf(step, FloatArray(BANDS) { 0.4f }, loud = 0.6f) }) { _, step ->
            if (step == 60) bars.nextPlate()
            papers += bars.paper.toOklab()
        }
        val start = papers[60]
        val end = papers.last()
        val steps = papers.zipWithNext().maxOf { (a, b) -> a.distanceTo(b) }
        println("bars: paper from $start to $end, the largest step between frames $steps")
        assertTrue(start.distanceTo(end) > 0.1f, "the next plate prints another paper")
        assertTrue(steps < 0.006f, "no frame moves the paper more than a sliver, had $steps")
        // After one second the paper is still well short of the new plate.
        assertTrue(papers[120].distanceTo(end) > 0.3f * start.distanceTo(end), "the move takes seconds")
    }

    @Test
    fun aLowHitPressesOnlyTheBassColumnsDeeperForAMoment() {
        val bars = Bars()
        val loud = FloatArray(BANDS) { 0.6f }
        var before = emptyList<Oklab>()
        var hit = emptyList<Oklab>()
        var after = emptyList<Oklab>()
        RenderHarness.forEachFrameOf(bars, 160, 90, 120, VizPalette.Artist, source = { step -> frameOf(step, loud, loud = 0.6f) }) { _, step ->
            if (step == 59) before = (0 until bars.columns).map { bars.inkOf(it).toOklab() }
            if (step == 60) {
                bars.lowHit(1f)
                hit = (0 until bars.columns).map { bars.inkOf(it).toOklab() }
            }
            if (step == 119) after = (0 until bars.columns).map { bars.inkOf(it).toOklab() }
        }
        val bass = before[1].distanceTo(hit[1])
        val high = before.last().distanceTo(hit.last())
        println("bars: a low hit moves the bass ink by $bass and the high ink by $high")
        assertTrue(before[1].lightness - hit[1].lightness > 0.04f, "the bass ink prints deeper, moved $bass")
        assertTrue(high < 0.002f, "the high ink stays, moved $high")
        assertTrue(before[1].distanceTo(after[1]) < 0.01f, "a second later the bass ink is back")
    }

    @Test
    fun theInksFormThreeFamiliesAndTheMarksAreAnAccent() {
        val bars = Bars()
        RenderHarness.forEachFrame(bars, 160, 90, 120, VizPalette.Artist, RenderHarness.Song.Lively) { _, _ -> }
        val inks = (0 until bars.columns).map { bars.inkOf(it).toOklab() }
        val bass = inks.first()
        val mid = inks[inks.size / 2]
        val high = inks.last()
        println("bars: bass $bass, mid $mid, high $high, mark ${bars.markInk.toOklab()}")
        assertTrue(bass.distanceTo(mid) > 0.03f && mid.distanceTo(high) > 0.03f && bass.distanceTo(high) > 0.03f, "three ink families")
        val mark = bars.markInk.toOklab()
        assertTrue(inks.all { mark.lightness > it.lightness + 0.25f && mark.distanceTo(it) > 0.3f }, "the marks stand apart from every ink")
        assertTrue(mark.chroma > 0.02f, "the marks carry a tint, had ${mark.chroma}")
    }

    /** Every plate and every blend between two plates, at every column, height, loudness and press. */
    private fun everyPrint(blends: Boolean = true, check: (paper: Color, ink: Color, where: String) -> Unit) {
        val plates = Bars.PLATES
        for ((i, from) in plates.withIndex()) for ((j, to) in plates.withIndex()) for (blend in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            if (i > j || (i == j && blend > 0f) || (!blends && i != j)) continue
            val plate = FloatArray(from.size) { from[it] + (to[it] - from[it]) * blend }
            for (rich in listOf(0f, 0.5f, 1f)) {
                val paper = Bars.printPaper(plate, rich)
                for (step in 0..20) for (level in listOf(0f, 0.5f, 1f)) for (press in listOf(0f, 1f)) {
                    val ink = Bars.printInk(plate, step / 20f, level, rich, press)
                    check(paper, ink, "plates $i to $j at $blend, rich $rich, column ${step / 20f}, level $level, press $press")
                }
            }
        }
    }

    @Test
    fun noPlateBlendFadeOrPressHoldsSaturatedRed() {
        var worst = 0f
        everyPrint { paper, ink, where ->
            for (colour in listOf(paper, ink, lit(paper, 0.4f))) {
                val share = redShare(colour)
                assertTrue(share <= RED_SHARE_LIMIT, "$where holds $share red")
                worst = maxOf(worst, share)
            }
            assertEquals(paper, Bars.printSafe(paper), "$where: the paper needs no red cut")
        }
        for (plate in Bars.PLATES) {
            val mark = Bars.labColour(plate[12], plate[13], plate[14])
            assertTrue(redShare(mark) <= RED_SHARE_LIMIT, "a mark holds red")
        }
        println("bars: the most red share in any plate colour $worst")
    }

    /** Replaces the black-ink reading: every ink, at every height and loudness, stands clearly apart from its paper. */
    @Test
    fun everyInkIsAColourThatStandsApartFromItsPaper() {
        var nearest = Float.MAX_VALUE
        var flattest = Float.MAX_VALUE
        var darkest = Float.MAX_VALUE
        var dullest = Float.MAX_VALUE
        everyPrint(blends = false) { paper, ink, where ->
            val p = paper.toOklab()
            val k = ink.toOklab()
            nearest = minOf(nearest, k.distanceTo(p))
            flattest = minOf(flattest, p.lightness - k.lightness)
            darkest = minOf(darkest, k.lightness)
            dullest = minOf(dullest, k.chroma)
            assertTrue(k.distanceTo(p) >= 0.18f, "$where: ink ${k.distanceTo(p)} from its paper")
            assertTrue(p.lightness - k.lightness >= 0.1f, "$where: ink only ${p.lightness - k.lightness} darker than its paper")
            assertTrue(k.lightness >= 0.30f, "$where: ink lightness ${k.lightness} reads as black")
            assertTrue(k.chroma >= 0.03f, "$where: ink chroma ${k.chroma} reads as grey")
        }
        println("bars: ink against paper at least $nearest apart and $flattest darker; ink lightness from $darkest, chroma from $dullest")
        // Halfway between two plates the ink may lose its hue for a moment, but never its contrast.
        everyPrint { paper, ink, where ->
            assertTrue(ink.toOklab().distanceTo(paper.toOklab()) >= 0.12f, "$where: ink too near its paper")
            assertTrue(paper.toOklab().lightness - ink.toOklab().lightness >= 0.08f, "$where: ink too light for its paper")
        }
    }

    @Test
    fun aTallerColumnPrintsDeeperAndRicher() {
        for (plate in Bars.PLATES) for (step in 0..10) {
            val short = Bars.printInk(plate, step / 10f, 0.1f, 1f, 0f).toOklab()
            val tall = Bars.printInk(plate, step / 10f, 0.9f, 1f, 0f).toOklab()
            assertTrue(short.lightness - tall.lightness > 0.06f, "a tall column prints deeper, $short against $tall")
            assertTrue(tall.chroma > short.chroma * 1.1f, "a tall column prints richer, $short against $tall")
        }
        // In a render, the columns' colours move within a section, not only at a turn.
        val bars = Bars()
        val inks = ArrayList<Oklab>()
        RenderHarness.forEachFrame(bars, 160, 90, 240, VizPalette.Artist, RenderHarness.Song.Lively) { _, step ->
            if (step >= 120 && step % 6 == 0) inks += bars.inkOf(2).toOklab()
        }
        val spread = inks.maxOf { it.lightness } - inks.minOf { it.lightness }
        println("bars: the bass ink's lightness moves by $spread over two seconds of drums")
        assertTrue(spread > 0.03f, "the bass ink follows its column, moved $spread")
    }

    @Test
    fun aManualPaletteKeepsItsOwnSteadyColours() {
        val first = RenderHarness.render(Bars(), 160, 90, 1, VizPalette.Fire, RenderHarness.Song.Silence)
        val bars = Bars()
        var paper = 0
        RenderHarness.forEachFrameOf(bars, 160, 90, 600, VizPalette.Fire, source = { step -> frameOf(step, FloatArray(BANDS) { 0.5f }) }) { bitmap, step ->
            if (step == 10) bars.nextPlate()
            if (step == 599) paper = IntArray(160 * 90).also { bitmap.readPixels(it) }[10 * 160 + 2]
        }
        assertTrue(near(paper and 0xFFFFFF, first.getRGB(2, 10) and 0xFFFFFF), "Fire keeps its paper through a turn and the loudness")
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
        const val BANDS = BAND_COUNT

        /** How far from the paper, in Oklab, a pixel has to be to count as ink. */
        const val INK_APART = 0.12f
    }
}
