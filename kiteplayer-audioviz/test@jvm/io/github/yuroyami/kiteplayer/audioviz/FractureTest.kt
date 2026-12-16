package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.FaultMotion
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Fracture
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.ObsidianTopology
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Fracture: one dark glass pane whose single crack opens on the beat and closes again. */
class FractureTest {

    init { useSkiaGraphics() }

    private val sizes = listOf(416 to 234, 216 to 384, 300 to 300, 160 to 90)

    @Test
    fun thePaneCoversTheViewWithNoGapAtRest() {
        for ((w, h) in sizes) {
            val t = ObsidianTopology().apply { build(w.toFloat(), h.toFloat()) }
            var uncovered = 0
            var doubled = 0
            for (gy in 0..40) for (gx in 0..40) {
                val x = (gx + 0.37f) / 41f * w
                val y = (gy + 0.61f) / 41f * h
                var inside = 0
                var strict = 0
                for (i in 0 until t.triangleCount) {
                    val e = coverage(t.x, t.y, t.triangleA[i], t.triangleB[i], t.triangleC[i], x, y)
                    if (e >= -1e-3f) inside++
                    if (e > 1e-2f) strict++
                }
                if (inside == 0) uncovered++
                if (strict > 1) doubled++
            }
            println("fracture pane at $w x $h: ${t.triangleCount} triangles, $uncovered points uncovered, $doubled covered twice")
            assertEquals(0, uncovered, "every point of the view lies on the pane at $w x $h")
            assertEquals(0, doubled, "no two facets overlap at $w x $h")
        }
    }

    @Test
    fun everyTriangleTurnsOneWayAndSharedEdgesRunOpposite() {
        for ((w, h) in sizes) {
            val t = ObsidianTopology().apply { build(w.toFloat(), h.toFloat()) }
            val directed = HashSet<Long>()
            var broad = 0
            for (i in 0 until t.triangleCount) {
                val a = t.triangleA[i]
                val b = t.triangleB[i]
                val c = t.triangleC[i]
                assertTrue(t.signedArea(t.x, t.y, a, b, c) > 0f, "triangle $i has area at $w x $h")
                for ((p, q) in listOf(a to b, b to c, c to a)) {
                    assertTrue(directed.add(p.toLong() * 1_000 + q), "edge $p to $q is walked once in each direction at $w x $h")
                }
                if (t.kind[i] != ObsidianTopology.KIND_BEVEL && visible(t, i, w, h)) broad++
            }
            println("fracture pane at $w x $h: $broad broad triangles in view")
            assertTrue(broad in 40..180, "a few broad facets fill the view at $w x $h, had $broad")
        }
    }

    @Test
    fun bothCopiesOfEveryCrackPointAreTheSameAtRest() {
        val t = ObsidianTopology().apply { build(416f, 234f) }
        for (k in 0 until ObsidianTopology.STATIONS) {
            val a = t.index(0, ObsidianTopology.SEAM, k)
            val b = t.index(1, ObsidianTopology.SEAM, k)
            assertEquals(t.x[a].toBits(), t.x[b].toBits())
            assertEquals(t.y[a].toBits(), t.y[b].toBits())
        }
        // The crack rises along x in a wide view and upward in a tall one.
        for (k in 1 until ObsidianTopology.STATIONS) {
            val a = t.index(0, ObsidianTopology.SEAM, k - 1)
            val b = t.index(0, ObsidianTopology.SEAM, k)
            assertTrue(t.x[b] > t.x[a], "the crack keeps moving right at point $k")
        }
        val tall = ObsidianTopology().apply { build(216f, 384f) }
        for (k in 1 until ObsidianTopology.STATIONS) {
            assertTrue(tall.y[tall.index(0, 0, k)] < tall.y[tall.index(0, 0, k - 1)], "the tall crack keeps rising at point $k")
        }
        // It enters below the left edge and leaves past the upper right in a wide view.
        assertTrue(t.x[0] < 0f && t.y[0] > 234f)
        val last = t.index(0, 0, ObsidianTopology.STATIONS - 1)
        assertTrue(t.x[last] > 416f && t.y[last] < 0f)
    }

    @Test
    fun repeatedHardHitsNeverTurnATriangleOver() {
        for ((w, h) in sizes) {
            val fracture = Fracture()
            fracture.params.forEach { it.value = it.max }
            fracture.topology.build(w.toFloat(), h.toFloat())
            val loud = FloatArray(ObsidianTopology.STATIONS) { 1f }
            var worst = Float.MAX_VALUE
            var widest = 0f
            for (frame in 0 until 240) {
                if (frame % 6 == 0) fracture.motion.lowHit(1f)
                if (frame % 15 == 0) fracture.motion.drop()
                if (frame % 4 == 0) fracture.motion.bodyHit(1f)
                fracture.motion.advance(1f / 60f, 1f, 1f, loud)
                fracture.shape()
                val t = fracture.topology
                for (i in 0 until t.triangleCount) {
                    worst = minOf(worst, t.signedArea(fracture.px, fracture.py, t.triangleA[i], t.triangleB[i], t.triangleC[i]))
                }
                widest = maxOf(widest, fracture.halfGap.max())
            }
            println("fracture at $w x $h under hard hits: smallest doubled area $worst, widest half gap $widest px")
            assertTrue(worst > 0f, "no triangle turns over at $w x $h")
            assertTrue(widest > 0.04f * minOf(w, h), "the hits open the crack at $w x $h, widest half gap $widest")
        }
    }

    @Test
    fun theCrackHealsToTheSameGeometry() {
        val fracture = Fracture()
        fracture.topology.build(208f, 117f)
        val quiet = FloatArray(ObsidianTopology.STATIONS)
        fracture.motion.advance(1f / 60f, 0f, 0f, quiet)
        fracture.shape()
        val rest = fracture.px.copyOf()
        val restY = fracture.py.copyOf()
        repeat(5) {
            fracture.motion.lowHit(1f)
            fracture.motion.drop()
            repeat(8) { fracture.motion.advance(1f / 60f, 0f, 0f, quiet); fracture.shape() }
        }
        assertTrue(!restY.contentEquals(fracture.py) || !rest.contentEquals(fracture.px), "the hits opened the crack")
        repeat(180) { fracture.motion.advance(1f / 60f, 0f, 0f, quiet) }
        fracture.shape()
        assertContentEquals(rest, fracture.px, "the crack closes onto the geometry it had before the hits")
        assertContentEquals(restY, fracture.py)
    }

    @Test
    fun aLowHitOpensFromTheMiddleOutward() {
        val motion = FaultMotion()
        val columns = FloatArray(ObsidianTopology.STATIONS)
        motion.advance(1f / 60f, 0f, 0f, columns)
        motion.lowHit(1f)
        motion.advance(0.02f, 0f, 0f, columns)
        val middleEarly = motion.gapAt(0.5f)
        val endEarly = motion.gapAt(0.02f)
        repeat(15) { motion.advance(1f / 60f, 0f, 0f, columns) }
        val endLater = motion.gapAt(0.02f)
        println("fracture: a low hit opens ${middleEarly} at the middle and $endEarly at the end, then $endLater at the end")
        assertTrue(middleEarly > endEarly * 1.5f, "the opening starts in the middle")
        assertTrue(endLater > endEarly, "the front reaches the ends")
        // A low hit alone opens the crack less than a drop.
        val dropped = FaultMotion()
        dropped.drop()
        dropped.advance(0.15f, 0f, 0f, columns)
        assertTrue(dropped.gapAt(0.5f) > middleEarly, "a drop opens it further than a low hit")
    }

    @Test
    fun aDropRisesHoldsAndClosesMonotonically() {
        assertEquals(0f, FaultMotion.dropEnvelope(0f))
        assertEquals(1f, FaultMotion.dropEnvelope(0.12f))
        assertEquals(1f, FaultMotion.dropEnvelope(0.19f))
        var last = 1f
        var age = 0.2f
        while (age < 1.3f) {
            val now = FaultMotion.dropEnvelope(age)
            assertTrue(now <= last, "the drop closes without bouncing at $age")
            last = now
            age += 0.01f
        }
        assertEquals(0f, FaultMotion.dropEnvelope(FaultMotion.DROP_END))
    }

    @Test
    fun aBreakdownFusesTheCrackIntoADimHairline() {
        fun after(driver: VizDriver, steps: Int): Pair<Float, Float> {
            val fracture = Fracture()
            var gap = 0f
            var light = 0f
            RenderHarness.forEachFrameOf(fracture, 160, 90, steps, VizPalette.Prism,
                source = { s -> InjectedFrames.frame(driver, s) }) { _, _ ->
                gap = fracture.halfGap.average().toFloat()
                light = fracture.strongestLight
            }
            return gap to light
        }
        val (openGap, openLight) = after(VizDriver.Level, 200)
        val (fusedGap, fusedLight) = after(VizDriver.Breakdown, 200)
        println("fracture: half gap $openGap and light $openLight playing, $fusedGap and $fusedLight in a breakdown")
        assertTrue(fusedGap < openGap * 0.3f, "a breakdown fuses the crack")
        assertTrue(fusedLight < openLight * 0.5f, "and dims it")
    }

    @Test
    fun reducedMotionHoldsTheCrackAndKeepsItsLight() {
        val fracture = Fracture()
        var first: FloatArray? = null
        var moved = 0f
        var lowest = Float.MAX_VALUE
        var highest = 0f
        RenderHarness.forEachFrameOf(fracture, 160, 90, 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step, strength = 1f) }, beforeDraw = { it.motionScale = 0f }) { _, step ->
            if (step < 20) return@forEachFrameOf
            val now = fracture.px.copyOf()
            first?.let { for (k in now.indices) moved = maxOf(moved, abs(now[k] - it[k])) } ?: run { first = now }
            lowest = minOf(lowest, fracture.meanLight)
            highest = maxOf(highest, fracture.meanLight)
        }
        println("fracture with reduced motion: corners moved $moved px, the light ran from $lowest to $highest")
        assertTrue(moved < 0.5f, "reduced motion holds the crack still, moved $moved px")
        assertTrue(highest > lowest * 1.05f, "the hits still light the crack")
    }

    @Test
    fun theBrightShareStaysSmallAtTheWidestOpening() {
        val fracture = Fracture()
        var brightest = 0f
        var median = 0f
        RenderHarness.forEachFrameOf(fracture, 208, 117, 200, VizPalette.Artist.let { paletteFor(it, fracture) },
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
            if (step < 60) return@forEachFrameOf
            val pixels = pixels(bitmap)
            brightest = maxOf(brightest, pixels.count { display(it) > 200f / 255f }.toFloat() / pixels.size)
            median = maxOf(median, percentile(pixels, 0.5f))
        }
        println("fracture at the widest opening: bright share $brightest, median luma $median")
        assertTrue(brightest < 0.06f, "the light through the crack stays a narrow share, had $brightest")
        assertTrue(median < 0.25f, "the pane stays dark glass, median $median")
    }

    @Test
    fun theLivelySongDrawsDarkGlassWithALitCrack() {
        val fracture = Fracture()
        assertEquals(PostSpec.Off, fracture.post)
        assertSame(Fracture.LOOK.palette, paletteFor(VizPalette.Artist, fracture), "Fracture shows its own look under Artist")
        var p10 = 0f
        var p50 = 0f
        var p90 = 0f
        RenderHarness.forEachFrame(fracture, 416, 234, 120, Fracture.LOOK.palette, RenderHarness.Song.Lively) { bitmap, step ->
            if (step != 119) return@forEachFrame
            val pixels = pixels(bitmap)
            p10 = percentile(pixels, 0.1f)
            p50 = percentile(pixels, 0.5f)
            p90 = percentile(pixels, 0.9f)
        }
        println("fracture brightness percentiles of 255: ${p10 * 255} ${p50 * 255} ${p90 * 255}, the target 5 15 80")
        assertTrue(p10 < 0.06f && p50 < 0.2f, "most of the pane is dark glass")
        assertTrue(p90 > p50 + 0.08f, "the crack and its facets are lit well above the glass")
    }

    @Test
    fun aBassHeavyPassageStillReadsAsOnePane() {
        val fracture = Fracture()
        val outer = ArrayList<Int>()
        val t = fracture.topology
        var stillOuter = true
        var rest: FloatArray? = null
        RenderHarness.forEachFrameOf(fracture, 160, 90, 600, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step % 30 < 15) VizDriver.Bass else VizDriver.LowHit, step) }) { _, step ->
            if (outer.isEmpty()) for (v in 0 until ObsidianTopology.VERTICES) if (t.rowOf(v) == ObsidianTopology.OUTER) outer += v
            val now = FloatArray(outer.size) { fracture.px[outer[it]] }
            if (rest == null) rest = now else if (!now.contentEquals(rest)) stillOuter = false
        }
        assertTrue(stillOuter, "ten seconds of bass never move the pane's outer edge, so it stays one object")
    }

    @Test
    fun silenceHoldsThePaneStillAndMusicMovesIt() {
        val quiet = meanChange(RenderHarness.Song.Silence)
        val lively = meanChange(RenderHarness.Song.Lively)
        println("fracture frame-to-frame change: silence $quiet, lively $lively")
        assertTrue(lively > 0.0008f, "the crack moves under music, changed $lively a frame")
        assertTrue(quiet <= 0.05f * lively, "silence holds the pane still: $quiet against $lively")
    }

    // Silence holding the light still is covered by silenceHoldsThePaneStillAndMusicMovesIt.
    @Test
    fun theStudioLightCreepsWhileMusicPlays() {
        val fracture = Fracture()
        var early = 0f
        RenderHarness.forEachFrameOf(fracture, 160, 90, 600, VizPalette.Artist, source = { step -> InjectedFrames.frame(null, step) }) { _, step ->
            if (step == 60) early = fracture.motion.stripAngle
        }
        val turned = abs(fracture.motion.stripAngle - early)
        println("fracture studio light turned $turned rad in nine seconds of music")
        assertTrue(turned > 0.2f, "the sheen travels across the glass while music plays")
    }

    @Test
    fun specularEdgesSitOnlyWhereTwoFacetsMeetAndTheForksStayOnTheCrack() {
        val topology = Fracture().topology
        topology.build(416f, 234f)
        assertTrue(topology.edgeCount > 40, "the pane has facet boundaries to rim, had ${topology.edgeCount}")
        for (e in 0 until topology.edgeCount) {
            val left = topology.edgeLeft[e]
            val right = topology.edgeRight[e]
            assertTrue(left != right, "edge $e separates two different facets")
            assertTrue(left >= 0 || right >= 0, "edge $e touches at least one broad facet")
        }
        assertTrue(topology.jag.any { it != 0f }, "the crack's light has a fine jag")
        for (f in 0 until ObsidianTopology.FORKS) {
            assertTrue(topology.forkStation[f] in 2 until ObsidianTopology.STATIONS - 2, "fork $f starts inside the crack")
        }
    }

    @Test
    fun tinyAndOddSizesStayFinite() {
        for ((w, h) in listOf(1 to 1, 2 to 3, 37 to 11, 11 to 37, 96 to 54)) {
            val fracture = Fracture()
            RenderHarness.forEachFrameOf(fracture, w, h, 40, VizPalette.Prism, source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { _, _ -> }
            for (v in 0 until ObsidianTopology.VERTICES) {
                assertTrue(fracture.px[v].isFinite() && fracture.py[v].isFinite(), "corner $v is finite at $w x $h")
            }
        }
    }

    @Test
    fun theInteriorLightStaysClearOfSaturatedRedInEveryPalette() {
        for (palette in VizPalette.entries) {
            for (colour in listOf(palette.mid, palette.high)) {
                val safe = SilkWeave.redSafe(colour)
                assertTrue(SilkWeave.redShare(safe) <= SilkWeave.RED_SHARE_LIMIT + 1e-3f, "${palette.name} lights the crack without saturated red")
            }
        }
        for (rgb in Fracture.SPECTRUM) {
            val r = rgb shr 16 and 0xFF
            assertTrue(FlashCaptureTest.redness((0xFF shl 24) or rgb) == 0f, "the fringe's warm end is orange, red $r")
        }
    }

    @Test
    fun aMorphTurnsTheStudioLightAndABirthRevealsABranch() {
        val fracture = Fracture()
        val before = fracture.motion.stripAngle
        fracture.motion.morph(0.5f)
        repeat(240) { fracture.motion.advance(1f / 60f, 0f, 0f, FloatArray(ObsidianTopology.STATIONS)) }
        assertTrue(abs(fracture.motion.stripAngle - before) > 0.5f, "a morph turns the strip")
        fracture.motion.birth()
        assertEquals(1, fracture.motion.revealed)
        RenderHarness.forEachFrame(fracture, 64, 36, 3600, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ -> }
        println("fracture: ${fracture.forms.morphs} morphs and ${fracture.forms.births} births in a minute of drums, form ${fracture.forms.form}")
        assertTrue(fracture.forms.form in Fracture.FORMS)
    }

    private fun visible(t: ObsidianTopology, i: Int, w: Int, h: Int): Boolean {
        val xs = floatArrayOf(t.x[t.triangleA[i]], t.x[t.triangleB[i]], t.x[t.triangleC[i]])
        val ys = floatArrayOf(t.y[t.triangleA[i]], t.y[t.triangleB[i]], t.y[t.triangleC[i]])
        return xs.max() > 0f && xs.min() < w && ys.max() > 0f && ys.min() < h
    }

    /** The smallest barycentric weight of ([x], [y]) in a triangle, negative outside. */
    private fun coverage(px: FloatArray, py: FloatArray, a: Int, b: Int, c: Int, x: Float, y: Float): Float {
        val d = (py[b] - py[c]) * (px[a] - px[c]) + (px[c] - px[b]) * (py[a] - py[c])
        val l1 = ((py[b] - py[c]) * (x - px[c]) + (px[c] - px[b]) * (y - py[c])) / d
        val l2 = ((py[c] - py[a]) * (x - px[c]) + (px[a] - px[c]) * (y - py[c])) / d
        return minOf(l1, l2, 1f - l1 - l2)
    }

    private fun meanChange(song: RenderHarness.Song): Float {
        var previous: IntArray? = null
        var sum = 0f
        var count = 0
        RenderHarness.forEachFrame(Fracture(), 160, 90, 150, VizPalette.Prism, song) { bitmap, step ->
            if (step < 60) return@forEachFrame
            val pixels = pixels(bitmap)
            previous?.let { before ->
                var change = 0f
                for (index in pixels.indices) change += abs(FlashCaptureTest.luma(pixels[index]) - FlashCaptureTest.luma(before[index]))
                sum += change / pixels.size
                count++
            }
            previous = pixels
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun percentile(pixels: IntArray, share: Float): Float {
        val lumas = FloatArray(pixels.size) { display(pixels[it]) }
        lumas.sort()
        return lumas[((lumas.size - 1) * share).toInt()]
    }

    /** Brightness as a display shows it, 0 to 1, from the encoded channels, as the target's percentiles were read. */
    private fun display(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

    private fun pixels(bitmap: ImageBitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
}
