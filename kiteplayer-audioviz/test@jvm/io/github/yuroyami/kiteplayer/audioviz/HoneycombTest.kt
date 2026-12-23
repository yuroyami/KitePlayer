package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.HiveField
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.HiveInk
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.HiveLayout
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.HiveMesh
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.HivePaint
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Honeycomb
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Honeycomb: a lit metal hive whose glass channel follows the bands, a low hit's wave and the sections. */
class HoneycombTest {

    init { useSkiaGraphics() }

    private fun frameOf(
        step: Int,
        bands: FloatArray,
        kick: Float = 0f,
        energy: Float = 0.5f,
        treble: Float = 0.25f,
        delta: Float = 1f / 60f,
    ): SpectrumFrame = SpectrumFrame(
        ptsMicros = (step * delta * 1_000_000).toLong(), bands = bands, peaks = bands, scope = FloatArray(64),
        level = energy, bass = 0f, mid = 0f, treble = treble, beat = kick, pulse = kick, kick = kick,
    )

    private fun flat(value: Float) = FloatArray(BANDS) { value }

    /** Bands 16 to 35 at 0.32, their neighbours at 0.17 and the rest at 0.035, as in the scripted capture. */
    // The places are shares of the spectrum, written in 48ths.
    private fun channel() = FloatArray(BANDS) {
        when (it * 48 / BANDS) {
            in 16 until 36 -> 0.32f
            in 12 until 16, in 36 until 40 -> 0.17f
            else -> 0.035f
        }
    }

    private fun run(honeycomb: Honeycomb, frames: Int, width: Int = 416, height: Int = 234, delta: Float = 1f / 60f,
                    motion: Float = 1f, source: (Int) -> SpectrumFrame, each: (Int) -> Unit = {}) {
        RenderHarness.forEachFrameOf(honeycomb, width, height, frames, VizPalette.Artist, source = source, delta = delta,
            beforeDraw = { it.motionScale = motion }) { _, step -> each(step) }
    }

    @Test
    fun theVolumeIsTheSumOfBinsZeroToSeventyNineOfTheBrowsersRow() {
        val honeycomb = Honeycomb()
        val analyser = honeycomb.analyser
        assertEquals(256, analyser.fftSize)
        assertEquals(128, analyser.binCount)
        assertEquals(0.8f, analyser.smoothing)
        assertEquals(-100f, analyser.minDecibels)
        assertEquals(-30f, analyser.maxDecibels)
        play(honeycomb, RenderHarness.Song.Lively, rate = 60, seconds = 2f)
        assertEquals(analyser.frequencyBytes.take(80).sum(), honeycomb.volume)
        assertTrue(honeycomb.volume > 4_000, "a loud drum loop gives a large volume, had ${honeycomb.volume}")
    }

    @Test
    fun theReadsRunEveryTwentyMillisecondsOfHeardTimeAtAnyScreenRate() {
        for (rate in listOf(30, 60, 90, 120, 144)) {
            val honeycomb = Honeycomb()
            play(honeycomb, RenderHarness.Song.Lively, rate = rate, seconds = 2f)
            assertTrue(honeycomb.ticks in 98L..100L, "$rate Hz gave ${honeycomb.ticks} reads in two seconds")
        }
        val silent = Honeycomb()
        play(silent, RenderHarness.Song.Silence, rate = 60, seconds = 2f)
        assertEquals(0L, silent.ticks, "silence is not heard, so nothing is read")
    }

    @Test
    fun everyNeighbourPairIsMutual() {
        for ((w, h) in listOf(416f to 234f, 216f to 384f, 133f to 416f, 416f to 173f)) {
            val layout = HiveLayout(w, h)
            for (cell in 0 until layout.count) for (k in 0 until 6) {
                val other = layout.neighbour[cell * 6 + k]
                if (other < 0) continue
                assertEquals(cell, layout.neighbour[other * 6 + (k + 3) % 6], "cell $cell direction $k at ${w}x$h")
            }
        }
    }

    @Test
    fun neighboursShareAWholeEdge() {
        val layout = HiveLayout(416f, 234f)
        val r = layout.radius
        var checked = 0
        for (cell in 0 until layout.count) for (edge in 0 until 6) {
            val other = layout.neighbour[cell * 6 + (edge + 1) % 6]
            if (other < 0) continue
            // Edge k of a cell is edge k + 3 of the neighbour, its corners in the other order.
            val ax = layout.x[cell] + layout.cornerX(edge, r)
            val ay = layout.y[cell] + layout.cornerY(edge, r)
            val bx = layout.x[cell] + layout.cornerX((edge + 1) % 6, r)
            val by = layout.y[cell] + layout.cornerY((edge + 1) % 6, r)
            val o = (edge + 3) % 6
            val cx = layout.x[other] + layout.cornerX(o, r)
            val cy = layout.y[other] + layout.cornerY(o, r)
            val dx = layout.x[other] + layout.cornerX((o + 1) % 6, r)
            val dy = layout.y[other] + layout.cornerY((o + 1) % 6, r)
            assertTrue(hypot(ax - dx, ay - dy) < 1e-3f && hypot(bx - cx, by - cy) < 1e-3f, "cell $cell edge $edge")
            checked++
        }
        assertTrue(checked > 500, "checked $checked shared edges")
    }

    @Test
    fun theViewIsCroppedThroughCellsAtEveryAspect() {
        assertEquals(4.4f, HiveLayout(1920f, 1080f).columns, 0.2f, "about four and a half large cells across a wide view")
        val tall = HiveLayout(216f, 384f).columns
        assertTrue(tall in 3.5f..4.5f, "a phone shows 3.5 to 4.5 large columns, had $tall")
        for (aspect in listOf(0.32f, 0.5625f, 1f, 1.78f, 2.4f)) {
            val w = 400f
            val h = w / aspect
            val layout = HiveLayout(w, h)
            val r = layout.radius
            // Every point of the view, at the plate and at the highest top, lies on a cell the view holds.
            for (iy in 0..40) for (ix in 0..40) {
                val px = w * ix / 40f
                val py = h * iy / 40f
                assertTrue(layout.cellAt(px, py) >= 0, "aspect $aspect: the plate at $px, $py")
                val raised = py + HiveLayout.RISE * r * (Honeycomb.IDLE + HiveMesh.RELIEF * 1.5f)
                assertTrue(layout.cellAt(px, raised) >= 0, "aspect $aspect: a raised top at $px, $py")
            }
            assertTrue(layout.count < 2_000, "aspect $aspect holds ${layout.count} cells")
        }
    }

    @Test
    fun theChannelRunsThroughTheThreeAnchorsAsConnectedCells() {
        for ((w, h) in listOf(416f to 234f, 216f to 384f)) {
            val layout = HiveLayout(w, h)
            val field = HiveField(layout, Honeycomb.SEED)
            val path = field.path
            assertTrue(path.size >= 5, "the channel has ${path.size} cells")
            for (i in 1 until path.size) {
                val a = path[i - 1]
                val b = path[i]
                assertTrue((0 until 6).any { layout.neighbour[a * 6 + it] == b }, "cells $i and ${i - 1} touch at ${w}x$h")
            }
            assertEquals(path.size, path.toSet().size, "no repeats")
            for ((share, cell) in listOf(0 to path.first(), 1 to path[nearestTo(layout, path, 0.51f, 0.54f)], 2 to path.last())) {
                val sx = layout.screenX(layout.x[cell]) / w
                val sy = layout.screenY(layout.y[cell], 0f) / h
                val gap = hypot((sx - HiveField.ANCHOR_X[share]) * w, (sy - HiveField.ANCHOR_Y[share]) * h)
                assertTrue(gap < 1.5f * layout.radius, "anchor $share is ${gap / layout.radius} radii from the channel at ${w}x$h")
            }
            assertTrue(field.branch.isNotEmpty(), "a short branch leaves the channel")
        }
    }

    private fun nearestTo(layout: HiveLayout, path: IntArray, x: Float, y: Float): Int = path.indices.minBy {
        hypot(layout.screenX(layout.x[path[it]]) - x * layout.width, layout.screenY(layout.y[path[it]], 0f) - y * layout.height)
    }

    @Test
    fun aBirthGrowsAnOffshootWithoutMovingTheChannel() {
        val layout = HiveLayout(416f, 234f)
        val field = HiveField(layout, Honeycomb.SEED)
        val path = field.path.copyOf()
        val branch = field.branch.copyOf()
        val before = FloatArray(layout.count) { field.distance[it * HiveField.FORM_COUNT + HiveField.BRANCHES] }
        field.addOffshoot()
        assertEquals(1, field.offshootCount)
        assertContentEquals(path, field.path)
        assertContentEquals(branch, field.branch)
        var nearer = 0
        for (cell in 0 until layout.count) {
            val after = field.distance[cell * HiveField.FORM_COUNT + HiveField.BRANCHES]
            assertTrue(after <= before[cell], "an offshoot only adds lit cells")
            if (after < before[cell]) nearer++
        }
        assertTrue(nearer > 0, "the offshoot lights cells that were dark")
    }

    @Test
    fun aQuietHiveIsAnUnlitRelief() {
        val honeycomb = Honeycomb()
        run(honeycomb, 120, source = { frameOf(it, flat(0f), energy = 0f) })
        val n = honeycomb.cellCount
        assertTrue(n > 30, "the view holds $n cells")
        val heights = (0 until n).map { honeycomb.heightOf(it) }
        assertTrue((0 until n).all { honeycomb.glowOf(it) == 0f && honeycomb.raiseOf(it) == 0f }, "nothing is lit or raised in a quiet hive")
        assertTrue(heights.max() - heights.min() > 0.3f * HiveLayout(416f, 234f).radius, "the prisms keep a deep idle relief")
        assertTrue(honeycomb.wallsShown > 0, "the relief shows a few walls")
        assertEquals(0, honeycomb.litWallsShown, "and none of them is lit")
    }

    @Test
    fun theChannelLightsAndMostTopsStayDark() {
        val honeycomb = Honeycomb()
        run(honeycomb, 90, source = { frameOf(it, channel()) })
        val n = honeycomb.cellCount
        val lit = (0 until n).count { honeycomb.glowOf(it) > 0.25f }
        val share = lit / n.toFloat()
        println("honeycomb: $lit of $n cells lit, walls ${honeycomb.wallsShown}, lit walls ${honeycomb.litWallsShown}")
        assertTrue(lit >= 4, "the channel lights, had $lit cells")
        assertTrue(share <= 0.35f, "at least 65 percent of the tops stay dark, lit $share")
        assertTrue(honeycomb.litWallsShown >= 4, "the lit cells show glass walls, had ${honeycomb.litWallsShown}")
    }

    @Test
    fun aLowZoneAndAHighZoneLightOppositeEndsOfTheChannel() {
        fun litProgress(low: Boolean): Float {
            val honeycomb = Honeycomb()
            val bands = FloatArray(BANDS) { if ((low && it < BANDS / 6) || (!low && it >= BANDS * 5 / 6)) 0.5f else 0f }
            run(honeycomb, 60, source = { frameOf(it, bands, energy = 0f) })
            val field = checkNotNull(honeycomb.field)
            var sum = 0f
            var weight = 0f
            for (cell in 0 until honeycomb.cellCount) {
                val g = honeycomb.glowOf(cell)
                sum += g * field.progress[cell * HiveField.FORM_COUNT + HiveField.VEIN]
                weight += g
            }
            assertTrue(weight > 1f, "something lit for the ${if (low) "low" else "high"} tone")
            return sum / weight
        }
        val low = litProgress(true)
        val high = litProgress(false)
        assertTrue(low < 0.25f && high > 0.75f, "low lights near the start ($low), high near the end ($high)")
    }

    @Test
    fun aLowHitReachesTheFirstHopAfter70Milliseconds() {
        for (rate in listOf(60, 120)) {
            val delta = 1f / rate
            val honeycomb = Honeycomb()
            val hitStep = rate / 2
            var cell = -1
            var best = 0f
            var bestStep = -1
            run(honeycomb, rate, delta = delta, source = { frameOf(it, flat(0f), kick = if (it == hitStep) 0.9f else 0f, delta = delta) }) { step ->
                val field = checkNotNull(honeycomb.field)
                if (cell < 0) cell = (0 until honeycomb.cellCount).first { field.fromOrigin[it] == 1f && field.distance[it * HiveField.FORM_COUNT] <= 1f }
                if (step >= hitStep && honeycomb.raiseOf(cell) > best) {
                    best = honeycomb.raiseOf(cell)
                    bestStep = step
                }
            }
            val seconds = (bestStep - hitStep) * delta
            println("honeycomb: the first hop peaks ${(seconds * 1000).toInt()} ms after the hit at $rate Hz")
            assertTrue(best > 0.05f, "the wave lifts the first hop, had $best")
            assertEquals(0.070f, seconds, 1f / 60f, "the first hop at $rate Hz")
        }
    }

    @Test
    fun repeatedHitsSaturateAndTheReliefStaysBounded() {
        val honeycomb = Honeycomb()
        val r = HiveLayout(416f, 234f).radius
        var most = 0f
        var highest = 0f
        run(honeycomb, 240, source = { frameOf(it, flat(0.9f), kick = if (it % 6 == 0) 1f else 0f) }) {
            for (cell in 0 until honeycomb.cellCount) {
                most = maxOf(most, honeycomb.raiseOf(cell))
                highest = maxOf(highest, honeycomb.heightOf(cell))
            }
        }
        assertTrue(most <= 1f, "the rise saturates at 1, had $most")
        assertTrue(highest <= r * (Honeycomb.IDLE + HiveMesh.RELIEF) + 1e-3f, "no top rises past 0.7 of a radius over the relief, had ${highest / r}")
        assertTrue(most > 0.9f, "loud bands and hits reach the full rise, had $most")
    }

    @Test
    fun aRaisedRearCellShowsItsFrontWallsAndNoWallShowsThroughATallerNeighbour() {
        val layout = HiveLayout(416f, 234f)
        val n = layout.count
        val heights = FloatArray(n)
        val glow = FloatArray(n)
        // One raised cell in the middle, all its neighbours flat.
        val raised = layout.cellAt(208f, 117f)
        heights[raised] = 8f
        glow[raised] = 1f
        val mesh = HiveMesh()
        val paint = HivePaint()
        val ink = inkOf(VizPalette.Classic, n)
        fun draw() {
            val bitmap = ImageBitmap(416, 234)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(416f, 234f)) {
                with(mesh) { draw(layout, heights, glow, FloatArray(n), FloatArray(n), paint, 0.91f, detailed = true, ink) }
            }
        }
        draw()
        val facing = (0 until 6).count { HiveLayout.EDGE_SIN[it] > HiveMesh.FACING_FLOOR }
        assertEquals(facing, mesh.walls, "the raised cell shows its walls that face the viewer, and nothing else does")
        assertEquals(facing, mesh.litWalls)
        // Raise the cell in front of it higher: the rear cell's wall toward it goes.
        val front = layout.neighbour[raised * 6 + 1]
        heights[front] = 12f
        draw()
        assertEquals(facing - 1 + facing, mesh.walls, "the taller front cell hides the wall behind it and shows its own")
        assertEquals(0f, HiveMesh.wallSpan(8f, 12f), "a wall never shows below a taller neighbour's top")
    }

    @Test
    fun aSectionMovesTheChannelToAnotherFormWithoutAJump() {
        val honeycomb = Honeycomb()
        var biggestStep = 0f
        var totalChange = 0f
        var answeredAt = -1
        val before = FloatArray(4_000)
        val previous = FloatArray(4_000)
        run(honeycomb, InjectedFrames.STRUCTURE_STEP + 100, source = { InjectedFrames.frame(VizDriver.Section, it) }) { step ->
            val n = honeycomb.cellCount
            if (step == InjectedFrames.STRUCTURE_STEP - 1) for (cell in 0 until n) before[cell] = honeycomb.raiseOf(cell)
            if (step >= InjectedFrames.STRUCTURE_STEP) {
                for (cell in 0 until n) biggestStep = maxOf(biggestStep, abs(honeycomb.raiseOf(cell) - previous[cell]))
                if (answeredAt < 0 && honeycomb.weightOf(HiveField.BRANCHES) > 0f) answeredAt = step
            }
            for (cell in 0 until n) previous[cell] = honeycomb.raiseOf(cell)
            if (step == InjectedFrames.STRUCTURE_STEP + 99) for (cell in 0 until n) totalChange = maxOf(totalChange, abs(honeycomb.raiseOf(cell) - before[cell]))
        }
        assertEquals("Branches", honeycomb.forms.form)
        assertEquals(InjectedFrames.STRUCTURE_STEP, answeredAt, "the change starts on the section's own step")
        assertTrue(totalChange > 0.15f, "the branch lights, the largest change was $totalChange")
        // Every change goes through a cell's own rise of 0.045 s, so no cell moves further in one frame.
        val attack = 1f - kotlin.math.exp(-(1f / 60f) / Honeycomb.ATTACK)
        assertTrue(biggestStep <= attack + 1e-3f, "no cell jumps at the section, the largest step was $biggestStep against $attack")
    }

    @Test
    fun aRestartDrawsTheSamePictureAgain() {
        val honeycomb = Honeycomb()
        fun pixels(): IntArray {
            val out = IntArray(160 * 90)
            RenderHarness.forEachFrame(honeycomb, 160, 90, 150, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
                if (step == 149) bitmap.readPixels(out)
            }
            return out
        }
        assertContentEquals(pixels(), pixels())
    }

    @Test
    fun drawsTheLivelySongAndStandsStillInSilence() {
        val silence = meanChange(RenderHarness.Song.Silence)
        val music = meanChange(RenderHarness.Song.Lively)
        println("honeycomb: change in silence $silence, under music $music")
        assertTrue(silence < 0.0005f, "silence should hold the picture still, changed $silence")
        assertTrue(music > 0.002f, "music should move the picture, changed $music")
    }

    /** The colours of [cells] cells under [palette]. */
    private fun inkOf(palette: VizPalette, cells: Int): HiveInk = HiveInk().apply { resize(cells); prepare(palette) }

    @Test
    fun aPaletteTintsTheGlassAndNotTheMetal() {
        val layout = HiveLayout(160f, 90f)
        val n = layout.count
        val heights = FloatArray(n) { 2f }
        val glow = FloatArray(n)
        val mesh = HiveMesh()
        val metal = inkOf(VizPalette.Fire, n)
        val other = inkOf(VizPalette.Ice, n)
        fun draw(ink: HiveInk): IntArray {
            val bitmap = ImageBitmap(160, 90)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(160f, 90f)) {
                with(mesh) { draw(layout, heights, glow, FloatArray(n), FloatArray(n), HivePaint(), 0.91f, detailed = true, ink) }
            }
            return IntArray(160 * 90).also { bitmap.readPixels(it) }
        }
        assertContentEquals(draw(metal), draw(other), "with no glass lit the two palettes draw the same metal")
        glow.fill(1f)
        val red = draw(metal)
        val blue = draw(other)
        assertTrue(!red.contentEquals(blue), "lit glass takes the palette")
        // The caps stay graphite on a lit cell: the middle of every whole cap is the same in both palettes.
        var caps = 0
        for (cell in 0 until n) {
            val px = (layout.screenX(layout.x[cell])).toInt()
            val py = (layout.screenY(layout.y[cell], 2f)).toInt()
            if (px !in 4 until 156 || py !in 4 until 86) continue
            caps++
            assertEquals(red[py * 160 + px], blue[py * 160 + px], "the cap of cell $cell stays graphite")
        }
        assertTrue(caps >= 4, "the view shows whole caps, had $caps")
    }

    @Test
    fun reducedMotionLiftsAFifthAndMovesTheRestIntoTheGlass() {
        fun read(motion: Float): Pair<Float, Float> {
            val honeycomb = Honeycomb()
            run(honeycomb, 90, motion = motion, source = { frameOf(it, channel()) })
            var raise = 0f
            var glow = 0f
            for (cell in 0 until honeycomb.cellCount) {
                raise = maxOf(raise, honeycomb.raiseOf(cell))
                glow += honeycomb.glowOf(cell)
            }
            return raise to glow
        }
        val (fullRaise, fullGlow) = read(1f)
        val (calmRaise, calmGlow) = read(0f)
        println("honeycomb: reduced motion lifts $calmRaise against $fullRaise, glass $calmGlow against $fullGlow")
        assertTrue(fullRaise > 0.2f, "the full view lifts the channel, had $fullRaise")
        assertTrue(calmRaise <= Honeycomb.CALM_LIFT * fullRaise + 0.02f, "reduced motion keeps a fifth of the lift, had $calmRaise against $fullRaise")
        assertTrue(calmGlow >= fullGlow, "the rest goes into the glass, had $calmGlow against $fullGlow")
    }

    @Test
    fun lightDriftsAlongTheChannelBetweenHits() {
        val honeycomb = Honeycomb()
        val samples = ArrayList<FloatArray>()
        run(honeycomb, 300, source = { frameOf(it, channel()) }) { step ->
            if (step >= 120 && step % 30 == 0) samples += FloatArray(honeycomb.cellCount) { honeycomb.glowOf(it) }
        }
        // With steady bands and no hits, the lit cells still change: the swell has moved along.
        var widest = 0f
        for (i in 1 until samples.size) for (cell in samples[i].indices) widest = maxOf(widest, abs(samples[i][cell] - samples[0][cell]))
        println("honeycomb: the drift moves a cell's glow by up to $widest")
        assertTrue(widest > 0.05f, "light drifts along the channel, widest change $widest")
        // And it is slow: no cell swings faster than a tenth of its range in half a second.
        var fastest = 0f
        for (i in 1 until samples.size) for (cell in samples[i].indices) fastest = maxOf(fastest, abs(samples[i][cell] - samples[i - 1][cell]))
        assertTrue(fastest < 0.25f, "the drift is slow, fastest step $fastest")
    }

    /** Plays [song] at [rate] through [honeycomb], as the player would, for the analyser tests kept from the port. */
    private fun play(
        honeycomb: Honeycomb,
        song: RenderHarness.Song,
        rate: Int,
        seconds: Float,
        width: Int = 320,
        height: Int = 200,
        density: Float = 1f,
        onFrame: () -> Unit = {},
    ) {
        val player = RenderHarness.player(song, seconds + 4f)
        val bitmap = ImageBitmap(width, height)
        val scope = CanvasDrawScope()
        val size = Size(width.toFloat(), height.toFloat())
        val delta = 1f / rate
        var elapsed = 0f
        var music = 0f
        honeycomb.reset()
        repeat((seconds * rate).roundToInt().coerceAtLeast(1)) {
            elapsed += delta
            val frame = player.next(delta)
            music += delta * frame.motionRate
            val state = VizRenderState(frame, elapsed, delta, VizPalette.Prism, music, player.future)
            scope.draw(Density(density), LayoutDirection.Ltr, Canvas(bitmap), size) {
                with(honeycomb) {
                    draw(state)
                    drawFront(state)
                }
            }
            onFrame()
        }
    }

    private fun meanChange(song: RenderHarness.Song): Float {
        var previous: IntArray? = null
        var total = 0f
        var counted = 0
        RenderHarness.forEachFrame(Honeycomb(), 160, 90, 180, VizPalette.Artist, song) { bitmap, step ->
            val pixels = IntArray(160 * 90)
            bitmap.readPixels(pixels)
            if (step >= 120) previous?.let { total += difference(it, pixels); counted++ }
            previous = pixels
        }
        return total / counted.coerceAtLeast(1)
    }

    private fun difference(a: IntArray, b: IntArray): Float {
        var sum = 0L
        for (i in a.indices) {
            val p = a[i]
            val q = b[i]
            sum += abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)) + abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)) + abs((p and 0xFF) - (q and 0xFF))
        }
        return sum / (a.size * 3f * 255f)
    }

    private companion object {
        const val BANDS = BAND_COUNT
    }

    /** [x] wrapped into -0.5 to 0.5, for a difference of two places on the colour cycle. */
    private fun cycle(x: Float): Float = x - floor(x + 0.5f)

    @Test
    fun aLowHitTurnsTheHuesOneStepAsItsWavePassesFromTheLowEnd() {
        val honeycomb = Honeycomb()
        val hitStep = 30
        var near = -1
        var far = -1
        val before = FloatArray(2)
        val passing = FloatArray(2)
        val after = FloatArray(2)
        run(honeycomb, 150, source = { frameOf(it, flat(0f), kick = if (it == hitStep) 0.9f else 0f) }) { step ->
            val field = checkNotNull(honeycomb.field)
            if (near < 0) {
                near = (0 until honeycomb.cellCount).first { field.fromOrigin[it] == 1f }
                far = (0 until honeycomb.cellCount).maxBy { field.fromOrigin[it] }
            }
            fun keep(into: FloatArray) {
                into[0] = honeycomb.phaseOf(near)
                into[1] = honeycomb.phaseOf(far)
            }
            if (step == hitStep - 1) keep(before)
            if (step == hitStep + 12) keep(passing)
            if (step == 149) keep(after)
        }
        // The flow moves every cell alike, so the difference between two cells is the hit's alone.
        val step = Honeycomb.KICK_STEP * 0.9f
        val ahead = cycle(passing[0] - before[0]) - cycle(passing[1] - before[1])
        val behind = cycle(after[0] - before[0]) - cycle(after[1] - before[1])
        println("honeycomb: a hit turns the near cell ${ahead / step} of a step ahead of the far one, then ${behind / step}")
        assertTrue(ahead > 0.8f * step, "the wave turns the hues near the low end first, ahead by $ahead of $step")
        assertEquals(0f, behind, 0.01f, "once the wave has passed every cell has turned the same step")
    }

    @Test
    fun aSectionADropAndABreakdownEachSpreadANewSchemeAsAFront() {
        for ((driver, scheme) in listOf(VizDriver.Section to "Toxic", VizDriver.Drop to "Rave", VizDriver.Breakdown to "Cool")) {
            val honeycomb = Honeycomb()
            var spread = 0f
            var least = 1f
            run(honeycomb, InjectedFrames.STRUCTURE_STEP + 120, source = { InjectedFrames.frame(driver, it) }) { step ->
                val n = honeycomb.cellCount
                if (step == InjectedFrames.STRUCTURE_STEP + 10) {
                    var low = 1f
                    var high = 0f
                    for (cell in 0 until n) {
                        low = minOf(low, honeycomb.turnOf(cell))
                        high = maxOf(high, honeycomb.turnOf(cell))
                    }
                    spread = high - low
                }
                if (step == InjectedFrames.STRUCTURE_STEP + 119) for (cell in 0 until n) least = minOf(least, honeycomb.turnOf(cell))
            }
            assertEquals(scheme, honeycomb.scheme, "after a $driver")
            assertTrue(spread > 0.8f, "a $driver's scheme reaches some cells before others, spread $spread")
            assertTrue(least > 0.999f, "two seconds after a $driver every cell has turned, the least was $least")
        }
    }

    @Test
    fun noColourOnTheCycleOrUnderAFrontLeansToSaturatedRed() {
        val ink = HiveInk()
        var worst = 0f
        var where = ""
        val artist = paletteFor(VizPalette.Artist, Honeycomb())
        for (palette in VizPalette.entries + artist) for (from in 0 until HiveInk.SCHEMES) for (to in 0 until HiveInk.SCHEMES) {
            ink.reset()
            ink.resize(1)
            ink.prepare(palette)
            ink.change(from)
            ink.settle()
            ink.change(to)
            for (p in 0 until 96) for (m in 0..10) {
                ink.phase[0] = p / 96f
                ink.turn[0] = m / 10f
                ink.read(0, 0f)
                val share = redShare(ink.r, ink.g, ink.b)
                if (share > worst) {
                    worst = share
                    where = "${palette.name} ${HiveInk.NAMES[from]} to ${HiveInk.NAMES[to]} at ${p / 96f}, turn ${m / 10f}"
                }
            }
        }
        println("honeycomb: the reddest glass has a red share of $worst ($where)")
        assertTrue(worst <= HiveInk.RED_LIMIT, "glass at a red share of $worst: $where")
    }

    @Test
    fun theBreakdownSchemeIsDarkerThanTheDropScheme() {
        val artist = paletteFor(VizPalette.Artist, Honeycomb())
        fun light(scheme: Int): Float {
            val ink = HiveInk()
            ink.resize(1)
            ink.prepare(artist)
            ink.change(scheme)
            ink.settle()
            var sum = 0f
            for (p in 0 until 96) {
                ink.phase[0] = p / 96f
                ink.turn[0] = 1f
                ink.read(0, 0f)
                sum += 0.2126f * ink.r + 0.7152f * ink.g + 0.0722f * ink.b
            }
            return sum / 96f
        }
        val cool = light(HiveInk.COOL)
        val rave = light(HiveInk.RAVE)
        println("honeycomb: mean glass light $cool in the breakdown scheme, $rave in the drop scheme")
        assertTrue(cool < 0.75f * rave, "a breakdown cools the glass, $cool against $rave")
    }
}
