package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Lines
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.RidgeHistory
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.RidgeInk
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.RidgeOcclusion
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.RidgeShaper
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import java.awt.image.BufferedImage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Lines: a fixed stack of ridges, each the music a little earlier, with hidden lines removed (#1060). */
class LinesTest {

    init { useSkiaGraphics() }

    @Test
    fun drawsSixtyFramesOfTheLivelySongWithInkAndNoBlowOut() {
        var peakInk = 0f
        var peakBlown = 0f
        RenderHarness.forEachFrame(Lines(), 320, 200, 60, VizPalette.Prism, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 30) return@forEachFrame
            val image = with(RenderHarness) { bitmap.toBufferedImage() }
            peakInk = maxOf(peakInk, inkFraction(image))
            peakBlown = maxOf(peakBlown, blownFraction(image))
        }
        assertTrue(peakInk > 0.004f, "the lines should put ink down, had $peakInk")
        assertTrue(peakBlown <= 0.3f, "the picture should not saturate to white, had $peakBlown")
    }

    @Test
    fun standsStillInSilenceAndMovesUnderMusic() {
        val silence = changeAndInk(RenderHarness.Song.Silence)
        val music = changeAndInk(RenderHarness.Song.Lively)
        assertTrue(silence.first < 0.0005f, "silence should hold the lines still, changed ${silence.first}")
        assertTrue(silence.second > 0.004f, "the quiet stack should stay on screen in silence, ink ${silence.second}")
        assertTrue(music.first > 0.001f, "music should move the lines, changed ${music.first}")
        assertTrue(silence.first <= 0.2f * music.first, "silence ${silence.first} against music ${music.first}")
    }

    /**
     * The old port let the flat lines show through a tall front ridge. Now the nearer ridge hides
     * them: straight down from its crest, nothing but its own stroke is lit.
     */
    @Test
    fun aTallFrontRidgeHidesTheLinesBehindIt() {
        // A quiet bed for six seconds, then a loud chord for the last 0.4 s: only the front rows rise.
        val cue = Cue(name = "Lines", keyFrame = 342, lobes = { s ->
            if (s < 0f) listOf(Lobe(0.5f, 0.05f, 0.0f)) else listOf(Lobe(0.5f, 0.05f, 0.6f))
        })
        val frames = CueFrames(cue, events = false)
        var last: BufferedImage? = null
        RenderHarness.forEachFrameOf(Lines(), 640, 360, 366, VizPalette.Prism, source = { frames.frame(it) }) { bitmap, step ->
            if (step == 365) last = with(RenderHarness) { bitmap.toBufferedImage() }
        }
        val image = checkNotNull(last)
        // The chord's ridge stands at x = 0.517, less the near row's stagger. Below the near row's crest at 0.66 nothing else is lit.
        val x = ((RidgeShaper.centreX(0.5f) - Lines.SHEAR * Lines.STAGGER_CENTRE) * image.width).toInt()
        val lowest = (image.height * 0.86f).toInt()
        val crest = (lowest downTo 0).first { lit(image.getRGB(x, it)) }
        println("front ridge: the lowest ink at x = $x is at ${crest / image.height.toFloat()} of the height")
        assertTrue(crest < image.height * 0.70f, "the rows behind the front ridge should be hidden, ink at $crest of ${image.height}")
    }

    /** The near to far silhouette matches a far to near reference that fills each ridge black and then strokes it. */
    @Test
    fun hiddenLinesMatchAFilledReference() {
        val random = Random(7)
        val width = 400
        val height = 220
        val rows = 22
        val vertices = 300
        val xs = FloatArray(vertices) { width * it / (vertices - 1f) }
        val all = Array(rows) { j ->
            val a = j / (rows - 1f)
            val bumps = List(3) { Triple(random.nextFloat(), 0.03f + 0.08f * random.nextFloat(), random.nextFloat()) }
            FloatArray(vertices) { v ->
                val x = v / (vertices - 1f)
                var h = 0f
                for ((m, w, amp) in bumps) h += amp * RidgeShaper.g(x - m, w)
                height * (0.87f - 0.40f * a - (0.21f + 0.14f * a) * h.coerceIn(0f, 1f) * RidgeShaper.window(x))
            }
        }
        val stroke = 1.2f
        val ours = draw(width, height) {
            val occlusion = RidgeOcclusion()
            occlusion.begin(vertices)
            for (j in 0 until rows) {
                val path = Path()
                occlusion.emit(xs, all[j], stroke / 2f, path)
                drawPath(path, Color.White, style = Stroke(stroke))
            }
        }
        val reference = draw(width, height) {
            for (j in rows - 1 downTo 0) {
                val fill = Path()
                fill.moveTo(xs[0], all[j][0])
                for (v in 1 until vertices) fill.lineTo(xs[v], all[j][v])
                fill.lineTo(width.toFloat(), height.toFloat())
                fill.lineTo(0f, height.toFloat())
                fill.close()
                drawPath(fill, Color.Black)
                val line = Path()
                line.moveTo(xs[0], all[j][0])
                for (v in 1 until vertices) line.lineTo(xs[v], all[j][v])
                drawPath(line, Color.White, style = Stroke(stroke))
            }
        }
        var lit = 0
        var differ = 0
        for (i in ours.indices) {
            val a = (ours[i] shr 8 and 0xFF) > 90
            val b = (reference[i] shr 8 and 0xFF) > 90
            if (a || b) lit++
            if (a != b) differ++
        }
        val share = differ / lit.toFloat()
        println("hidden lines against the filled reference: $differ of $lit lit pixels differ, ${"%.3f".format(share)}")
        assertTrue(share < 0.08f, "the visible lines should match the reference, $differ of $lit differ")
    }

    @Test
    fun aRowIsCutWhereItCrossesTheSilhouette() {
        val occlusion = RidgeOcclusion()
        val xs = floatArrayOf(0f, 10f)
        occlusion.begin(2)
        occlusion.emit(xs, floatArrayOf(100f, 100f), 0f, Path())
        // The back row rises from 10 px below the front row to 10 px above it: visible from t = 0.5.
        val path = Path()
        occlusion.emit(xs, floatArrayOf(110f, 90f), 0f, path)
        assertEquals(1, occlusion.pieces)
        val bounds = path.getBounds()
        assertEquals(5f, bounds.left, 1e-3f)
        assertEquals(10f, bounds.right, 1e-3f)
        // A third row level with the silhouette inside half a stroke stays hidden.
        occlusion.emit(xs, floatArrayOf(99.6f, 99.6f), 0.5f, Path())
        assertEquals(0, occlusion.pieces)
    }

    @Test
    fun theWinnerChangingInsideAColumnKeepsItsBend() {
        val occlusion = RidgeOcclusion()
        val xs = floatArrayOf(0f, 10f)
        occlusion.begin(2)
        // Two front rows cross in the middle of the column: the silhouette is a V that peaks up at t = 0.5.
        occlusion.emit(xs, floatArrayOf(100f, 80f), 0f, Path())
        occlusion.emit(xs, floatArrayOf(80f, 100f), 0f, Path())
        // A row at 88 is above the V's dip at 90 there, so it shows in the middle only.
        val path = Path()
        occlusion.emit(xs, floatArrayOf(88f, 88f), 0f, path)
        val bounds = path.getBounds()
        println("a row through the bend shows from ${bounds.left} to ${bounds.right}")
        assertEquals(1, occlusion.pieces)
        assertEquals(4f, bounds.left, 0.05f)
        assertEquals(6f, bounds.right, 0.05f)
    }

    @Test
    fun theProfileIsSmoothWithFlatEnds() {
        val bands = FloatArray(BAND_COUNT) { 0.1f + 0.4f * RidgeShaper.g((it - BAND_COUNT * 0.625f) / BAND_COUNT, 0.08f) }
        val profile = shaped(bands)
        val slope = FloatArray(profile.size)
        Lines.slopes(profile, slope)
        val n = 2000
        val h = FloatArray(n + 1) { Lines.clamp(Lines.sample(profile, slope, it / n.toFloat())) * RidgeShaper.window(it / n.toFloat()) }
        // A kink makes the change of slope between samples stay the same as the samples get finer; a
        // smooth curve's falls in step with them.
        val coarse = steepestTurn(profile, slope, n)
        val fine = steepestTurn(profile, slope, 4 * n)
        val endSlope = maxOf(abs(h[1] - h[0]), abs(h[n] - h[n - 1])) * n
        println("profile: steepest change of slope per sample $coarse at $n samples, $fine at ${4 * n}, end slope $endSlope")
        assertTrue(fine < 0.4f * coarse, "the slope should be continuous: $coarse then $fine")
        for (i in 0..(0.04f * n).toInt()) assertEquals(0f, h[i], 1e-6f, "the left end is level at $i")
        for (i in (0.97f * n).toInt()..n) assertEquals(0f, h[i], 1e-6f, "the right end is level at $i")
        assertTrue(endSlope < 1e-3f, "the ends should be flat, slope $endSlope")
    }

    @Test
    fun aChordOfThreeSeparatedBandsGivesThreeLobes() {
        val bands = FloatArray(BAND_COUNT) { 0.02f }
        for (share in listOf(0.13f, 0.5f, 0.88f)) bands[(share * BAND_COUNT).toInt()] = 0.45f
        val profile = shaped(bands)
        val peaks = (1 until profile.size - 1).filter { profile[it] > profile[it - 1] && profile[it] >= profile[it + 1] && profile[it] > 0.1f }
        println("chord lobes at sites $peaks")
        assertEquals(3, peaks.size, "three lobes, found $peaks")
        for (k in 0 until 2) {
            val trough = (peaks[k]..peaks[k + 1]).minOf { profile[it] }
            assertTrue(trough < 0.5f * minOf(profile[peaks[k]], profile[peaks[k + 1]]), "a real trough between lobes $k and ${k + 1}: $trough")
        }
    }

    @Test
    fun realTonesLandInTheirRanges() {
        val ranges = listOf(80.0 to (0.17f..0.34f), 1_000.0 to (0.34f..0.65f), 8_000.0 to (0.65f..0.87f))
        for ((hertz, range) in ranges) {
            val tone = FloatArray(48_000 * 8) { 0.5f * sin(2.0 * PI * hertz * it / 48_000.0).toFloat() }
            val player = SongPlayer(tone)
            var frame = player.next(1f / 60f)
            repeat(60) { frame = player.next(1f / 60f) }
            // As drawn: the profile under the window that lays the ends flat.
            val profile = shaped(frame.bands)
            val peak = profile.indices.maxBy { profile[it] * RidgeShaper.window(RidgeShaper.siteX(it)) }
            val x = RidgeShaper.siteX(peak)
            println("a $hertz Hz tone peaks at x = $x")
            assertTrue(x in range, "$hertz Hz should peak in $range, it peaks at $x")
        }
        assertEquals(0.17f, RidgeShaper.centreX(0f), 1e-6f)
        assertEquals(0.34f, RidgeShaper.centreX(0.26f), 1e-6f)
        assertEquals(0.65f, RidgeShaper.centreX(0.68f), 1e-6f)
        assertEquals(0.87f, RidgeShaper.centreX(1f), 1e-6f)
    }

    /** Hits of 0.1 s that end 1.2, 0.6 and 0 s ago are found at those ages at every screen rate. */
    @Test
    fun aBurstIsFoundAtItsAgeAtFourUpdateRates() {
        for (rate in listOf(30, 60, 90, 120)) {
            val history = RidgeHistory()
            val quiet = FloatArray(RidgeShaper.SITES)
            val loud = FloatArray(RidgeShaper.SITES) { 1f }
            val steps = (1.3f * rate).toInt()
            val hit = (0.1f * rate).toInt()
            fun heard(n: Int) = n in 1..hit || n in steps - (0.6f * rate).toInt() - hit + 1..steps - (0.6f * rate).toInt() || n in steps - hit + 1..steps
            for (n in 0..steps) history.push(if (heard(n)) loud else quiet, if (n == 0) 0f else 1f / rate)
            val out = FloatArray(RidgeShaper.SITES)
            val values = FloatArray(1201) { history.profileAt(it / 1000f, out); out[0] }
            val peaks = (0..1200).filter { a ->
                values[a] > 0.3f && (a == 0 || values[a] >= values[a - 1]) && (a == 1200 || values[a] > values[a + 1])
            }
            println("$rate Hz: bursts found at ages ${peaks.map { it / 1000f }}")
            assertEquals(3, peaks.size, "$rate Hz: three bursts, found at $peaks")
            val expected = listOf(0f, 0.6f, 1.2f)
            for (k in 0..2) assertEquals(expected[k], peaks[k] / 1000f, 1f / 40f + 1f / rate, "$rate Hz burst $k")
        }
    }

    @Test
    fun agesGrowMonotonicallyAndAPauseWritesNothing() {
        val history = RidgeHistory()
        val quiet = FloatArray(RidgeShaper.SITES)
        val loud = FloatArray(RidgeShaper.SITES) { 1f }
        history.push(quiet, 0f)
        history.push(loud, 1f / 60f)
        val out = FloatArray(RidgeShaper.SITES)
        var lastAge = -1f
        repeat(50) {
            history.push(quiet, 1f / 60f)
            val age = (0..1200).maxBy { a -> history.profileAt(a / 1000f, out); out[5] } / 1000f
            assertTrue(age > lastAge, "the burst should only age, $age after $lastAge")
            lastAge = age
        }
        val stored = history.stored
        val carry = history.carry
        repeat(30) { history.push(quiet, 0f) }
        assertEquals(stored, history.stored, "a pause writes no row")
        assertEquals(carry, history.carry, "a pause keeps the carry")
    }

    @Test
    fun aHeldSineNeverDriftsSideways() {
        val tone = FloatArray(48_000 * 8) { 0.5f * sin(2.0 * PI * 600.0 * it / 48_000.0).toFloat() }
        val player = SongPlayer(tone)
        val lines = Lines()
        RenderHarness.forEachFrameOf(lines, 160, 90, 180, VizPalette.Prism, source = { player.next(1f / 60f) }) { _, _ -> }
        val out = FloatArray(RidgeShaper.SITES)
        val peaks = (0..12).map { k ->
            lines.history.profileAt(k * 0.1f, out)
            out.indices.maxBy { out[it] }
        }
        println("held sine peak site at ages 0 to 1.2 s: $peaks")
        // The grain of the ridges may move the summit by one site; a drift would carry it on.
        assertTrue(peaks.max() - peaks.min() <= 1, "every age should hold the peak at the same place, $peaks")
    }

    @Test
    fun aKickBumpTravelsBackThroughTheStack() {
        val hit = InjectedFrames.HIT_STEPS[0]
        val kicked = run(VizDriver.LowHit)
        val still = run(null)
        val early = rowsOfDifference(kicked[hit + 6], still[hit + 6])
        val late = rowsOfDifference(kicked[hit + 42], still[hit + 42])
        println("kick difference: 0.1 s after at mean row $early, 0.7 s after at mean row $late of 180")
        assertTrue(early > 0f && late > 0f, "the kick should show at both times, $early and $late")
        assertTrue(late < early - 20f, "the bump should move back up the stack, from $early to $late")
        // 1.6 s on, only the tail of the bump's slow fall is left, and it sits at the back.
        val gone = countOfDifference(kicked[hit + 100], still[hit + 100])
        val first = countOfDifference(kicked[hit + 6], still[hit + 6])
        val tail = rowsOfDifference(kicked[hit + 100], still[hit + 100])
        println("kick pixels: $first at 0.1 s, $gone at 1.6 s, at mean row $tail")
        assertTrue(gone < first, "1.6 s on the bump should be smaller, $gone pixels against $first")
        assertTrue(tail < early - 20f, "1.6 s on the bump should be at the back, at row $tail")
    }

    @Test
    fun theStackStaysInsideTheViewAtFullRelief() {
        val loud = Cue(name = "Lines", keyFrame = 240, lobes = { listOf(Lobe(0.5f, 0.6f, 0.85f)) })
        val frames = CueFrames(loud, events = false)
        val lines = Lines()
        lines.params.first { it.name == "Relief" }.value = 1.5f
        var last: BufferedImage? = null
        RenderHarness.forEachFrameOf(lines, 400, 200, 240, VizPalette.Prism, source = { frames.frame(it) }) { bitmap, step ->
            if (step == 239) last = with(RenderHarness) { bitmap.toBufferedImage() }
        }
        val image = checkNotNull(last)
        val rows = (0 until image.height).filter { y -> (0 until image.width).any { x -> lit(image.getRGB(x, y)) } }
        println("full relief: ink from row ${rows.first()} to row ${rows.last()} of 200")
        assertTrue(rows.first() >= (0.10f * 200).toInt(), "the summit should stay below 0.10 of the height, it reaches ${rows.first()}")
        assertTrue(rows.last() <= (0.90f * 200).toInt(), "the near row should stay above 0.90 of the height, it reaches ${rows.last()}")
    }

    @Test
    fun rowsStaySpacedAndAPhoneDrawsAround20() {
        for ((w, h) in listOf(160f to 90f, 416f to 234f, 1920f to 1080f, 3840f to 2160f)) {
            val rows = Lines.rowsFor(w, h)
            val spacing = 0.40f * h / (rows - 1)
            println("$w x $h: $rows rows, ${"%.2f".format(spacing)} px apart, stroke ${Lines.strokeFor(w, h)}")
            assertTrue(spacing >= 2.6f * Lines.strokeFor(w, h), "$w x $h: rows $spacing px apart")
            assertTrue(Lines.strokeFor(w, h) >= 1f, "never under one pixel")
        }
        assertEquals(24, Lines.rowsFor(416f, 234f))
        assertTrue(Lines.rowsFor(216f, 384f) in 18..22, "a phone draws 18 to 22 rows, had ${Lines.rowsFor(216f, 384f)}")
        assertEquals(Lines.verticesFor(400f, false) / 2, Lines.verticesFor(400f, true), "low detail halves the vertices")
    }

    @Test
    fun theScriptedMomentPutsTheSummitAtTheBackAndTheFrontLevel() {
        val cue = checkNotNull(CaptureCues.of("Lines"))
        val frames = CueFrames(cue)
        var last: BufferedImage? = null
        RenderHarness.forEachFrameOf(Lines(), 409, 218, cue.keyFrame + 1, VizPalette.Artist, source = { frames.frame(it) }) { bitmap, step ->
            if (step == cue.keyFrame) last = with(RenderHarness) { bitmap.toBufferedImage() }
        }
        val image = checkNotNull(last)
        var topX = 0
        var topY = image.height
        for (x in 0 until image.width) for (y in 0 until topY) if (lit(image.getRGB(x, y))) { topX = x; topY = y; break }
        // The near row: the lowest lit pixel in each column of the middle half.
        val nearRows = (image.width / 4 until 3 * image.width / 4).map { x -> (image.height - 1 downTo 0).first { lit(image.getRGB(x, it)) } }
        println("scripted moment: summit at (${topX / 409f}, ${topY / 218f}), near row from ${nearRows.min()} to ${nearRows.max()}")
        assertTrue(topX / 409f in 0.62f..0.78f, "the summit should be right of the middle, at ${topX / 409f}")
        assertTrue(topY / 218f in 0.08f..0.22f, "the summit should reach near the top, at ${topY / 218f}")
        // The profile follows the cue's last fall with a short lag, so a few pixels of the summit stay at the front.
        assertTrue(nearRows.max() - nearRows.min() <= 10, "the front should be almost level, from ${nearRows.min()} to ${nearRows.max()}")
    }

    @Test
    fun aSeekClearsThePast() {
        val cue = Cue(name = "Lines", keyFrame = 240, lobes = { listOf(Lobe(0.5f, 0.06f, 0.5f)) })
        val frames = CueFrames(cue, events = false)
        val lines = Lines()
        val out = FloatArray(RidgeShaper.SITES)
        RenderHarness.forEachFrameOf(lines, 160, 90, 241, VizPalette.Prism, source = { step ->
            val frame = frames.frame(step)
            // The last frame jumps back two seconds with a quiet spectrum, as a seek does.
            if (step == 240) SpectrumFrame(ptsMicros = frame.ptsMicros - 2_000_000L, bands = FloatArray(BAND_COUNT), peaks = FloatArray(BAND_COUNT),
                scope = FloatArray(0), level = 0.3f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f) else frame
        }) { _, _ -> }
        lines.history.profileAt(0.6f, out)
        assertTrue(out.max() < 0.01f, "the ridge from before the seek should be gone, ${out.max()}")
    }

    @Test
    fun resetRepeatsThePictureExactly() {
        val lines = Lines()
        val first = pixelsAt(lines, 90)
        val second = pixelsAt(lines, 90)
        assertTrue(first.contentEquals(second), "a reset should start the same run again")
    }

    @Test
    fun morphsAndBirthsChangeTheShapeOverTime() {
        val lines = Lines()
        var broadMoved = 0f
        RenderHarness.forEachFrame(lines, 96, 54, 7_200, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ ->
            broadMoved = maxOf(broadMoved, lines.broadValue)
        }
        val forms = checkNotNull(lines.forms)
        println("two minutes of drums: ${forms.morphs} morphs, ${forms.births} births, broad up to $broadMoved, harmonics ${lines.harmonicsValue}")
        assertTrue(forms.morphs >= 3, "morphs ${forms.morphs}")
        assertTrue(forms.births >= 1, "births ${forms.births}")
        assertTrue(broadMoved > 0.5f, "a morph should widen the shoulder, it reached $broadMoved")
    }

    @Test
    fun reducedMotionLowersTheRidgesAndKeepsTheHistory() {
        val cue = Cue(name = "Lines", keyFrame = 240, lobes = { listOf(Lobe(0.5f, 0.06f, 0.5f)) })
        fun top(motion: Float): Int {
            val frames = CueFrames(cue, events = false)
            var image: BufferedImage? = null
            RenderHarness.forEachFrameOf(Lines(), 320, 180, 240, VizPalette.Prism, source = { frames.frame(it) },
                beforeDraw = { it.motionScale = motion }) { bitmap, step ->
                if (step == 239) image = with(RenderHarness) { bitmap.toBufferedImage() }
            }
            val picture = checkNotNull(image)
            return (0 until picture.height).first { y -> (0 until picture.width).any { lit(picture.getRGB(it, y)) } }
        }
        val full = top(1f)
        val calm = top(0f)
        println("highest ink: full motion $full, reduced motion $calm")
        assertTrue(calm > full + 5, "reduced motion should lower the ridges, $calm against $full")
    }

    @Test
    fun theArtistLookIsIvoryOnBlackAndNoPaletteHoldsSaturatedRed() {
        val look = Lines().artistLook
        assertEquals(RidgeInk.IVORY, look.high)
        assertEquals(RidgeInk.BLACK, look.background)
        for (palette in VizPalette.entries) {
            val line = RidgeInk.lineFor(palette)
            val ground = RidgeInk.groundFor(palette)
            assertTrue(redShare(line) <= RidgeInk.LINE_RED_SHARE + 1e-3f, "${palette.name} line red share ${redShare(line)}")
            assertTrue(ground.toOklab().toOklch().lightness <= 0.17f, "${palette.name} ground stays dark")
        }
    }

    /** A loud passage lights the lines more than a quiet one, and the light follows slowly. */
    @Test
    fun theLevelSetsTheLineLightSlowly() {
        val ink = RidgeInk()
        ink.prepare(VizPalette.Artist, 1f, 1f, 24)
        // The colours keep their full light, and the strength the lines are drawn at carries the level.
        fun light() = ink.row(0).luminance() * ink.lineAlpha.pow(2.2f)
        val loud = light()
        ink.prepare(VizPalette.Artist, 1f, Lines.GLOW_REST, 24)
        val quiet = light()
        println("line light: loud $loud, quiet $quiet")
        assertTrue(quiet < 0.6f * loud, "a quiet passage should dim the lines, $quiet against $loud")
        // Lit by a loud cue, then one frame of silence: the light has barely moved.
        val cue = Cue(name = "Lines", keyFrame = 120, lobes = { listOf(Lobe(0.5f, 0.1f, 0.6f)) })
        val frames = CueFrames(cue, events = false)
        val lines = Lines()
        val glow = FloatArray(122)
        RenderHarness.forEachFrameOf(lines, 160, 90, 122, VizPalette.Artist, source = { step ->
            val frame = frames.frame(step)
            if (step < 121) frame else SpectrumFrame(ptsMicros = frame.ptsMicros, bands = FloatArray(BAND_COUNT), peaks = FloatArray(BAND_COUNT),
                scope = FloatArray(0), level = 0f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)
        }) { _, step -> glow[step] = lines.glowValue }
        val before = glow[120]
        assertTrue(before > Lines.GLOW_REST, "the cue should light the lines, $before")
        assertTrue(before - glow[121] < 0.1f * before, "one frame should move the light little, ${glow[121]} after $before")
    }

    private fun steepestTurn(profile: FloatArray, slope: FloatArray, n: Int): Float {
        val h = FloatArray(n + 1) { Lines.clamp(Lines.sample(profile, slope, it / n.toFloat())) * RidgeShaper.window(it / n.toFloat()) }
        var worst = 0f
        for (i in 1 until n) worst = maxOf(worst, abs((h[i + 1] - h[i]) - (h[i] - h[i - 1])) * n)
        return worst
    }

    private fun shaped(bands: FloatArray): FloatArray {
        val out = FloatArray(RidgeShaper.SITES)
        RidgeShaper().shape(bands, out, RidgeShaper.SHOULDER, 0f, 0f, 1f)
        return out
    }

    private fun draw(width: Int, height: Int, block: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit): IntArray {
        val bitmap = ImageBitmap(width, height)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
            drawRect(Color.Black)
            block()
        }
        return IntArray(width * height).also { bitmap.readPixels(it) }
    }

    /** The pixels of every step of a 180 by 180 run where only the first hit of [driver] lands. */
    private fun run(driver: VizDriver?): List<IntArray> {
        val out = ArrayList<IntArray>()
        RenderHarness.forEachFrameOf(Lines(), 180, 180, 240, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step < InjectedFrames.HIT_STEPS[1]) driver else null, step) },
        ) { bitmap, _ -> out += IntArray(180 * 180).also { bitmap.readPixels(it) } }
        return out
    }

    /** The mean row of the pixels that differ between [a] and [b], or 0 when none do. */
    private fun rowsOfDifference(a: IntArray, b: IntArray): Float {
        var sum = 0L
        var count = 0
        for (i in a.indices) if (abs((a[i] shr 8 and 0xFF) - (b[i] shr 8 and 0xFF)) > 40) {
            sum += i / 180
            count++
        }
        return if (count == 0) 0f else sum / count.toFloat()
    }

    private fun countOfDifference(a: IntArray, b: IntArray): Int =
        a.indices.count { abs((a[it] shr 8 and 0xFF) - (b[it] shr 8 and 0xFF)) > 40 }

    private fun pixelsAt(lines: Lines, frames: Int): IntArray {
        var pixels = IntArray(0)
        RenderHarness.forEachFrame(lines, 160, 90, frames, VizPalette.Prism, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == frames - 1) pixels = IntArray(160 * 90).also { bitmap.readPixels(it) }
        }
        return pixels
    }

    /** The mean frame-to-frame change over the last second of three, and the ink of the last frame. */
    private fun changeAndInk(song: RenderHarness.Song): Pair<Float, Float> {
        var previous: IntArray? = null
        var change = 0f
        var counted = 0
        var ink = 0f
        RenderHarness.forEachFrame(Lines(), 320, 200, 180, VizPalette.Prism, song) { bitmap, step ->
            val pixels = IntArray(320 * 200)
            bitmap.readPixels(pixels)
            if (step >= 120) {
                previous?.let {
                    change += difference(it, pixels)
                    counted++
                }
            }
            previous = pixels
            if (step == 179) ink = inkFraction(with(RenderHarness) { bitmap.toBufferedImage() })
        }
        return change / counted.coerceAtLeast(1) to ink
    }

    private fun difference(a: IntArray, b: IntArray): Float {
        var sum = 0L
        for (index in a.indices) {
            sum += abs((a[index] shr 16 and 0xFF) - (b[index] shr 16 and 0xFF)) +
                abs((a[index] shr 8 and 0xFF) - (b[index] shr 8 and 0xFF)) +
                abs((a[index] and 0xFF) - (b[index] and 0xFF))
        }
        return sum / (a.size * 3f * 255f)
    }

    private fun lit(pixel: Int): Boolean = (pixel shr 8 and 0xFF) > 60

    /** How much of the image stopped being the corner colour, as the contact sheet measures it. */
    private fun inkFraction(image: BufferedImage): Float {
        val background = image.getRGB(0, 0)
        var different = 0
        for (y in 0 until image.height step 2) {
            for (x in 0 until image.width step 2) {
                val pixel = image.getRGB(x, y)
                val distance = abs((pixel shr 16 and 0xFF) - (background shr 16 and 0xFF)) +
                    abs((pixel shr 8 and 0xFF) - (background shr 8 and 0xFF)) +
                    abs((pixel and 0xFF) - (background and 0xFF))
                if (distance > 18) different++
            }
        }
        return different.toFloat() / ((image.width / 2) * (image.height / 2))
    }

    /** How much of the image is at or near full brightness on every channel, as the contact sheet measures it. */
    private fun blownFraction(image: BufferedImage): Float {
        var blown = 0
        for (y in 0 until image.height step 2) {
            for (x in 0 until image.width step 2) {
                val pixel = image.getRGB(x, y)
                if ((pixel shr 16 and 0xFF) > 245 && (pixel shr 8 and 0xFF) > 245 && (pixel and 0xFF) > 245) blown++
            }
        }
        return blown.toFloat() / ((image.width / 2) * (image.height / 2))
    }
}
