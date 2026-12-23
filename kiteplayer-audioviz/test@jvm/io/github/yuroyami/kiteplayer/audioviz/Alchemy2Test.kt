package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.field.MemoryField
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.Alchemy2
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.FoldFlow
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.InkRim
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.LeafTracer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Alchemy 2 is an emerald ink eddy round a tilted black opening. The memory field keeps a layer of
 * every new sound and carries it outward, and a drop lays one gold filament that the same flow
 * carries off.
 */
class Alchemy2Test {

    init { useSkiaGraphics() }

    @Test
    fun theFieldHoldsTheWaveformAMomentLater() {
        val playing = Alchemy2()
        val silent = Alchemy2()
        var inkAfterSilence = 1f
        var inkWhilePlaying = 0f
        RenderHarness.forEachFrame(playing, 96, 54, 600, VizPalette.Prism, RenderHarness.Song.Lively) { _, step ->
            if (step == 599) inkWhilePlaying = playing.fieldInkShare()
        }
        RenderHarness.forEachFrame(silent, 96, 54, 600, VizPalette.Prism, RenderHarness.Song.Silence) { _, step ->
            if (step == 599) inkAfterSilence = silent.fieldInkShare()
        }
        println("alchemy: ink share $inkWhilePlaying playing, $inkAfterSilence silent")
        assertTrue(inkWhilePlaying > 0.05f, "the field holds ink while music plays")
        assertTrue(inkAfterSilence < inkWhilePlaying, "silence writes nothing new")
    }

    @Test
    fun aKickPushesTheFieldOutward() {
        val plain = Alchemy2()
        val kicked = Alchemy2()
        var plainInk = 0f
        var kickedInk = 0f
        // Both runs write the same lip; the kick shows in how far out the older ink has been carried.
        RenderHarness.forEachFrameOf(plain, 96, 54, 70, VizPalette.Prism, source = { InjectedFrames.frame(null, it) }) { _, step ->
            if (step == 69) plainInk = plain.fieldMeanRadius()
        }
        RenderHarness.forEachFrameOf(kicked, 96, 54, 70, VizPalette.Prism, source = { InjectedFrames.frame(VizDriver.LowHit, it) }) { _, step ->
            if (step == 69) kickedInk = kicked.fieldMeanRadius()
        }
        println("alchemy: mean ink radius $plainInk plain, $kickedInk after a kick")
        assertTrue(kickedInk > plainInk, "the kick on step 66 must have pushed ink outward by step 69: $plainInk against $kickedInk")
    }

    /** One stripe of ink, carried by the flow alone, sits further out at 0, 0.5, 1 and 2 seconds. */
    @Test
    fun aStripeTravelsOutwardAtTheFlowsSpeed() {
        val rim = InkRim()
        rim.layout(16f / 9f)
        rim.evaluate(0f, FloatArray(0), 1f, FloatArray(0), 0f, 1f)
        val flow = FoldFlow(rim)
        val outward = 0.13f * rim.d
        flow.prepare(outward, 0.15f * rim.d, 1f, 0f)
        val field = MemoryField(rows = 108).also { it.size(16f / 9f); it.halfLife = 100f }
        val away = 0.04f * rim.d
        val xs = FloatArray(InkRim.SAMPLES + 1) { rim.xs[it] + rim.normalX[it] * away }
        val ys = FloatArray(InkRim.SAMPLES + 1) { rim.ys[it] + rim.normalY[it] * away }
        field.line(xs, ys, xs.size, 1f, 1f)
        val distances = ArrayList<Float>()
        var elapsed = 0f
        for (until in listOf(0f, 0.5f, 1f, 2f)) {
            while (elapsed < until - 1e-4f) {
                field.advance(flow, 1f / 60f)
                elapsed += 1f / 60f
            }
            distances += meanDistance(field, rim)
        }
        println("alchemy: stripe distance from the lip at 0, 0.5, 1 and 2 s: $distances")
        for (i in 1 until distances.size) assertTrue(distances[i] > distances[i - 1], "the stripe moves outward: $distances")
        val travelled = distances[2] - distances[0]
        assertTrue(travelled in 0.6f * outward..1.8f * outward, "one second carries the stripe about the outward speed $outward, carried $travelled")
    }

    @Test
    fun nothingMovesWhileThePlayerIsPaused() {
        val alchemy = Alchemy2()
        val player = RenderHarness.player(RenderHarness.Song.Lively, 8f)
        var last: io.github.yuroyami.kiteplayer.audioviz.SpectrumFrame? = null
        var first: IntArray? = null
        var phaseAtPause = 0f
        var inkAtPause = 0f
        var differing = -1
        RenderHarness.forEachFrameOf(alchemy, 96, 54, 300, VizPalette.Artist, source = { step ->
            if (step < 180) player.next(1f / 60f).also { last = it }
            else checkNotNull(last).withPulseHeld().withEvents(held = true)
        }) { bitmap, step ->
            if (step == 200) {
                first = IntArray(96 * 54).also { bitmap.readPixels(it) }
                phaseAtPause = alchemy.phase
                inkAtPause = alchemy.fieldInkAt(0.9f, -0.4f)
            }
            if (step == 299) {
                val now = IntArray(96 * 54).also { bitmap.readPixels(it) }
                differing = now.indices.count { now[it] != checkNotNull(first)[it] }
            }
        }
        assertEquals(phaseAtPause, alchemy.phase, "the eddy's phase holds under a pause")
        assertEquals(inkAtPause, alchemy.fieldInkAt(0.9f, -0.4f), "the ink holds under a pause")
        assertEquals(0, differing, "no pixel changes under a pause")
    }

    @Test
    fun aDropLaysOneGoldFilamentThatRidesTheInkAndLeaves() {
        val alchemy = Alchemy2()
        var goldBefore = -1
        var mostGold = 0
        var seenActive = false
        var endedAt = -1
        val gaps = ArrayList<Float>()
        val inkUnder = ArrayList<Float>()
        val frames = InjectedFrames.STRUCTURE_STEP + 60 * 14
        RenderHarness.forEachFrameOf(alchemy, 160, 90, frames, VizPalette.Artist,
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
            val pixels = IntArray(160 * 90).also { bitmap.readPixels(it) }
            if (step == InjectedFrames.STRUCTURE_STEP - 2) goldBefore = goldPixels(pixels)
            val tracer = alchemy.filament
            if (tracer.active) {
                seenActive = true
                mostGold = maxOf(mostGold, goldPixels(pixels))
                // Every quarter second: the particles stay in order, close together and on the ink.
                if ((step - InjectedFrames.STRUCTURE_STEP) % 15 == 0) {
                    var widest = 0f
                    var ink = 0f
                    var counted = 0
                    for (i in 1 until LeafTracer.COUNT) {
                        widest = maxOf(widest, kotlin.math.hypot(tracer.xs[i] - tracer.xs[i - 1], tracer.ys[i] - tracer.ys[i - 1]))
                    }
                    for (i in 0 until LeafTracer.COUNT) {
                        val x = tracer.xs[i]
                        val y = tracer.ys[i]
                        if (abs(x) > 16f / 9f || abs(y) > 1f) continue
                        assertFalse(tracer.insideCore(x, y), "the filament never crosses the opening")
                        ink += alchemy.fieldInkAt(x, y)
                        counted++
                    }
                    gaps += widest / (tracer.length() / (LeafTracer.COUNT - 1)).coerceAtLeast(1e-4f)
                    if (counted > 0) inkUnder += ink / counted
                }
            } else if (seenActive && endedAt < 0) {
                endedAt = step
            }
        }
        println("alchemy: gold pixels $goldBefore before the drop, $mostGold at most; gap ratios $gaps; ink under the filament $inkUnder; ended at $endedAt")
        assertEquals(0, goldBefore, "no gold before the drop")
        assertTrue(seenActive, "the drop lays a filament")
        assertTrue(mostGold in 1..(160 * 90 / 25), "one filament covers a bounded area, had $mostGold gold pixels")
        assertTrue(gaps.all { it < 1.2f }, "the particles stay evenly spaced along the line: $gaps")
        assertTrue(inkUnder.take(4).all { it > 0.05f }, "the filament rides the ink it was laid on: $inkUnder")
        assertTrue(endedAt in InjectedFrames.STRUCTURE_STEP until frames, "the filament thins out or leaves the view")
    }

    @Test
    fun theOpeningStaysBlackAtHighDriveAndSitsRightOfTheMiddle() {
        val alchemy = Alchemy2()
        val width = 160
        val height = 90
        var brightest = 0f
        var darkX = 0.0
        var darkCount = 0
        RenderHarness.forEachFrame(alchemy, width, height, 600, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 120 || step % 20 != 0) return@forEachFrame
            val pixels = IntArray(width * height).also { bitmap.readPixels(it) }
            val rim = alchemy.lip
            for (y in 0 until height) for (x in 0 until width) {
                val cx = (x + 0.5f - width * 0.5f) / (height * 0.5f)
                val cy = (y + 0.5f - height * 0.5f) / (height * 0.5f)
                val l = luma(pixels[y * width + x])
                // Well inside the lip: the inner 60 percent of the ellipse.
                if (rim.ellipseDistance(cx, cy) < -0.4f * rim.radiusB) brightest = maxOf(brightest, l)
                if (l < 0.03f) {
                    darkX += x
                    darkCount++
                }
            }
        }
        val meanDark = (darkX / darkCount.coerceAtLeast(1)).toFloat() / width
        println("alchemy: brightest pixel in the core $brightest, dark pixels centred at $meanDark of the width")
        assertTrue(brightest < 0.06f, "the core stays black at high drive, had $brightest")
        assertTrue(meanDark in 0.52f..0.75f, "the opening sits a little right of the middle, at $meanDark")
    }

    @Test
    fun thePictureHasNoMirrorSymmetryAndRunsOffEveryEdge() {
        val alchemy = Alchemy2()
        val width = 160
        val height = 90
        var pixels = IntArray(0)
        RenderHarness.forEachFrame(alchemy, width, height, 240, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 239) pixels = IntArray(width * height).also { bitmap.readPixels(it) }
        }
        var mirrorDifference = 0f
        var spin = 0f
        for (y in 0 until height) for (x in 0 until width) {
            val l = luma(pixels[y * width + x])
            mirrorDifference += abs(l - luma(pixels[y * width + (width - 1 - x)]))
            spin += abs(l - luma(pixels[(height - 1 - y) * width + (width - 1 - x)]))
        }
        val mean = pixels.sumOf { luma(it).toDouble() }.toFloat() / pixels.size
        fun edgeMean(cells: List<Int>) = cells.sumOf { luma(pixels[it]).toDouble() }.toFloat() / cells.size
        val left = edgeMean((0 until height).map { it * width })
        val right = edgeMean((0 until height).map { it * width + width - 1 })
        val top = edgeMean((0 until width).toList())
        val bottom = edgeMean((0 until width).map { (height - 1) * width + it })
        println("alchemy: mean luma $mean, mirror difference ${mirrorDifference / pixels.size}, half-turn difference ${spin / pixels.size}, edges $left $right $top $bottom")
        assertTrue(mirrorDifference / pixels.size > 0.15f * mean, "no mirror symmetry")
        assertTrue(spin / pixels.size > 0.15f * mean, "no half-turn symmetry")
        for (edge in listOf(left, right, top, bottom)) assertTrue(edge > 0.3f * mean, "the layers run off every edge: $left $right $top $bottom against $mean")
    }

    @Test
    fun noColourOfAnyPaletteHoldsSaturatedRed() {
        for (palette in VizPalette.entries + VizPalette.Artist) {
            var worst = 0f
            RenderHarness.forEachFrameOf(Alchemy2(), 96, 54, InjectedFrames.STRUCTURE_STEP + 60, palette,
                source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
                if (step % 20 != 0) return@forEachFrameOf
                for (pixel in IntArray(96 * 54).also { bitmap.readPixels(it) }) {
                    if (luma(pixel) < 0.05f) continue
                    worst = maxOf(worst, redShare(pixel))
                }
            }
            println("alchemy: ${palette.name} red share at most $worst")
            assertTrue(worst <= 0.75f, "${palette.name}: red share $worst")
        }
    }

    @Test
    fun theArtistLookIsJadeAndMintOnNearBlack() {
        val alchemy = Alchemy2()
        val look = paletteFor(VizPalette.Artist, alchemy)
        assertTrue(look !== VizPalette.Prism, "Alchemy 2 has a look of its own")
        var green = 0
        var lit = 0
        RenderHarness.forEachFrame(alchemy, 96, 54, 240, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step != 239) return@forEachFrame
            for (pixel in IntArray(96 * 54).also { bitmap.readPixels(it) }) {
                if (luma(pixel) < 0.05f) continue
                lit++
                val r = pixel shr 16 and 0xFF
                val g = pixel shr 8 and 0xFF
                val b = pixel and 0xFF
                if (g > r && g >= b) green++
            }
        }
        println("alchemy: $green of $lit lit pixels lean green")
        assertTrue(green > 0.95f * lit, "the ink is jade and mint")
    }

    @Test
    fun reducedMotionHoldsTheDriftAndKeepsNewLayers() {
        val alchemy = Alchemy2()
        RenderHarness.forEachFrame(alchemy, 96, 54, 240, VizPalette.Artist, RenderHarness.Song.Lively,
            beforeDraw = { it.motionScale = 0f }) { _, _ -> }
        println("alchemy: phase ${alchemy.phase} and ${alchemy.crests} crests with reduced motion")
        assertEquals(0f, alchemy.phase, "reduced motion holds the drift round the opening")
        assertTrue(alchemy.crests > 4, "reduced motion keeps writing new layers")
    }

    @Test
    fun morphsTurnTheEddyAndBirthsAddAnEddy() {
        val alchemy = Alchemy2()
        val seen = LinkedHashSet<String>()
        RenderHarness.forEachFrame(alchemy, 96, 54, 7_200, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ ->
            seen += alchemy.forms.form
        }
        println("alchemy: forms seen $seen, ${alchemy.forms.morphs} morphs, ${alchemy.forms.births} births")
        assertTrue(alchemy.forms.births >= 2, "two minutes of drums must birth at least twice")
        assertTrue(seen.size >= 2, "two minutes of drums must show more than one form, showed $seen")
        assertEquals(FoldFlow.MOST_EDDIES, alchemy.currents.eddies, "births add eddies up to three")
    }

    @Test
    fun theLipIsClosedAndKeepsTheOpening() {
        val rim = InkRim()
        rim.layout(16f / 9f)
        val loud = FloatArray(256) { if (it % 2 == 0) 1f else -1f }
        rim.evaluate(3f, loud, 3f, FloatArray(BAND_COUNT) { 1f }, 1f, 1.4f)
        assertEquals(rim.xs[0], rim.xs[InkRim.SAMPLES], "the rim closes")
        assertEquals(rim.ys[0], rim.ys[InkRim.SAMPLES], "the rim closes")
        for (i in 0 until InkRim.SAMPLES) {
            assertTrue(rim.push[i] >= -0.45f * rim.radiusB - 1e-6f, "the opening never closes at sample $i: ${rim.push[i]}")
        }
        // The seam: the last step round the rim is no larger than a typical one.
        val seam = kotlin.math.hypot(rim.xs[InkRim.SAMPLES] - rim.xs[InkRim.SAMPLES - 1], rim.ys[InkRim.SAMPLES] - rim.ys[InkRim.SAMPLES - 1])
        val typical = (1 until InkRim.SAMPLES).maxOf { kotlin.math.hypot(rim.xs[it] - rim.xs[it - 1], rim.ys[it] - rim.ys[it - 1]) }
        assertTrue(seam <= typical, "no step where the waveform's ends meet: $seam against $typical")
        assertFalse(rim.tall)
        rim.layout(9f / 16f)
        assertTrue(rim.tall && rim.radiusB > rim.radiusA, "a tall view stands the opening up")
    }

    /** The ink-weighted mean distance outside the lip's ellipse of ink above a fifth. */
    private fun meanDistance(field: MemoryField, rim: InkRim): Float {
        var weighted = 0f
        var total = 0f
        for (row in 0 until field.rows) for (column in 0 until field.columns) {
            val x = field.xOf(column)
            val y = field.yOf(row)
            val ink = field.inkAt(x, y)
            if (ink < 0.2f) continue
            weighted += ink * rim.ellipseDistance(x, y)
            total += ink
        }
        return if (total > 0f) weighted / total else 0f
    }

    /** Pixels whose red leads their blue by a clear margin: gold, amber, orange. */
    private fun goldPixels(pixels: IntArray): Int = pixels.count {
        val r = it shr 16 and 0xFF
        val b = it and 0xFF
        r > 120 && r > b + 60
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

    private fun redShare(pixel: Int): Float {
        fun linear(c: Int): Float = (c / 255f).pow(2.2f)
        val r = linear(pixel shr 16 and 0xFF)
        val sum = r + linear(pixel shr 8 and 0xFF) + linear(pixel and 0xFF)
        return if (sum > 0f) r / sum else 0f
    }
}
