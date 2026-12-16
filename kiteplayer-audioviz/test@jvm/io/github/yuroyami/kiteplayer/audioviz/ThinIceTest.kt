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
import io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState
import io.github.yuroyami.kiteplayer.audioviz.viz.drawComposedFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IceContacts
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IceCrossing
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IceFronts
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IceLayout
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IcePaint
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IceSeam
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.ThinIce
import io.github.yuroyami.kiteplayer.audioviz.viz.restart
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Thin Ice: two fixed ring sources in dark ice, whose crossings leave frost on a fault. */
class ThinIceTest {

    init { useSkiaGraphics() }

    private val bands = FloatArray(32) { 0.4f }

    @Test
    fun crossingsFollowTheCircleFormula() {
        val out = FloatArray(2)
        // Equal radii cross on the bisector, at a = L / 2.
        assertEquals(IceCrossing.TWO, IceCrossing.of(1f, 0.6f, 0.6f, out))
        assertTrue(abs(out[0] - 0.5f) < 1e-5f && abs(out[1] - sqrt(0.36f - 0.25f)) < 1e-5f, "equal radii: a ${out[0]}, h ${out[1]}")
        // rA + rB = L touches once.
        assertEquals(IceCrossing.TANGENT, IceCrossing.of(1f, 0.5f, 0.5f, out))
        // Disjoint, nested and coincident circles have no crossing.
        assertEquals(IceCrossing.NONE, IceCrossing.of(1f, 0.3f, 0.3f, out))
        assertEquals(IceCrossing.NONE, IceCrossing.of(1f, 3f, 0.5f, out))
        assertEquals(IceCrossing.NONE, IceCrossing.of(0f, 0.5f, 0.5f, out))
        // Any two crossings lie on both circles.
        val points = IceCrossing.points(0.2f, 0.3f, 0.5f, 0.9f, 0.6f, 0.4f)
        assertEquals(2, points.size)
        for ((x, y) in points) {
            val ra = sqrt((x - 0.2f) * (x - 0.2f) + (y - 0.3f) * (y - 0.3f))
            val rb = sqrt((x - 0.9f) * (x - 0.9f) + (y - 0.6f) * (y - 0.6f))
            assertTrue(abs(ra - 0.5f) < 1e-4f && abs(rb - 0.4f) < 1e-4f, "crossing $x, $y is ${ra}, $rb from the centres")
        }
    }

    /** Runs a hit at each source together and answers when the fronts first touched, in heard seconds. */
    private fun firstTouch(rate: Int): Pair<Float, IceContacts> {
        val fronts = IceFronts()
        val contacts = IceContacts()
        fronts.add(0, 1f, 0f, 0L, bands)
        fronts.add(1, 1f, 0f, 10_000L, bands)
        val step = 1f / rate
        var elapsed = 0f
        var touched = -1f
        while (elapsed < 1.5f) {
            fronts.advance(step)
            elapsed += step
            contacts.advance(fronts, step, 1f, null)
            if (touched < 0f && contacts.tangencies > 0) touched = elapsed - contacts.lastTangencyLag
        }
        return touched to contacts
    }

    @Test
    fun hitsHeardTogetherFirstTouchAfterAboutPoint82Seconds() {
        val (touched, contacts) = firstTouch(60)
        val expected = (0.5f - IceFronts.RADIUS_START) / IceFronts.RATE
        println("thin ice: first touch at $touched, expected $expected")
        assertTrue(abs(touched - expected) < 0.005f, "first touch at $touched, expected $expected")
        assertTrue(abs(expected - 0.82f) < 0.01f)
        assertTrue(contacts.laid > 0, "the touch laid frost")
    }

    @Test
    fun theDeliveryRateDoesNotMoveTheContacts() {
        val (slow, slowContacts) = firstTouch(30)
        val (fast, fastContacts) = firstTouch(120)
        assertTrue(abs(slow - fast) < 0.005f, "first touch at $slow at 30 Hz and $fast at 120 Hz")
        // The first marks sit at the tangency point, the middle of the sources, at either rate.
        for (contacts in listOf(slowContacts, fastContacts)) {
            var nearest = Float.MAX_VALUE
            for (index in 0 until contacts.filled) {
                val du = contacts.markU[index] - 0.5f
                val dv = contacts.markV[index]
                nearest = minOf(nearest, sqrt(du * du + dv * dv))
            }
            assertTrue(nearest < 0.01f, "a mark sits on the tangency point, nearest $nearest")
        }
        val ratio = slowContacts.laid / fastContacts.laid.toFloat()
        assertTrue(ratio in 0.75f..1.33f, "marks follow distance, not frames: ${slowContacts.laid} and ${fastContacts.laid}")
    }

    @Test
    fun oneFamilyAloneLeavesNoContact() {
        val fronts = IceFronts()
        val contacts = IceContacts()
        repeat(90) { frame ->
            if (frame % 30 == 0) fronts.add(0, 1f, 0f, frame * 16_667L, bands)
            fronts.advance(1f / 60f)
            contacts.advance(fronts, 1f / 60f, 1f, null)
        }
        assertEquals(0, contacts.laid, "rings of one source never cross each other")
    }

    @Test
    fun eachSourceKeepsAtMostThreeFronts() {
        val fronts = IceFronts()
        repeat(120) { frame ->
            if (frame % 6 == 0) {
                fronts.add(0, 0.5f + 0.02f * (frame % 5), 0f, frame * 16_667L, bands)
                fronts.add(1, 0.6f, 0f, frame * 16_667L, bands)
            }
            fronts.advance(1f / 60f)
            assertTrue(fronts.activeCount(0) <= IceFronts.ACTIVE && fronts.activeCount(1) <= IceFronts.ACTIVE,
                "at most three active fronts a source, had ${fronts.activeCount(0)} and ${fronts.activeCount(1)}")
            assertTrue(fronts.active <= 6)
        }
    }

    @Test
    fun hitsWithin45MillisecondsMakeOneFront() {
        val fronts = IceFronts()
        fronts.add(0, 0.5f, 0f, 1_000_000L, bands)
        fronts.add(0, 0.9f, 0f, 1_040_000L, bands)
        assertEquals(1, fronts.activeCount(0))
        fronts.add(0, 0.9f, 0f, 1_100_000L, bands)
        assertEquals(2, fronts.activeCount(0))
    }

    @Test
    fun frostMarksAreGoneTwoSecondsAfterTheyAreLaid() {
        val contacts = IceContacts()
        assertTrue(contacts.fadeAt(0f) > 0.99f && contacts.fadeAt(1f) < 1f && contacts.fadeAt(2f) == 0f)
        val (_, laidOnce) = firstTouch(60)
        assertTrue(laidOnce.liveMarks() > 0)
        val fronts = IceFronts()
        // No front is left, so nothing new is laid and every mark ages out.
        repeat(130) { laidOnce.advance(fronts, 1f / 60f, 1f, null) }
        assertEquals(0, laidOnce.liveMarks(), "every mark has gone after two seconds")
    }

    @Test
    fun aDropRevealsTheFaultAndErasesItFromBothEndsTowardTheMiddle() {
        val seam = IceSeam(170L)
        seam.reveal()
        seam.advance(0.2f)
        assertTrue(seam.revealAt(0.5f) == 1f && seam.revealAt(0.02f) == 0f, "the reveal runs out from the middle")
        seam.advance(0.25f)
        assertTrue(seam.revealAt(0.02f) == 1f && seam.revealAt(0.98f) == 1f, "the reveal holds the whole fault")
        seam.advance(0.65f)
        assertTrue(seam.revealAt(0.5f) == 1f && seam.revealAt(0.05f) == 0f && seam.revealAt(0.95f) == 0f,
            "the erase eats both ends first")
        seam.advance(0.8f)
        assertTrue(seam.revealAge < 0f, "the reveal is over after ${IceSeam.REVEAL_END} s")
    }

    @Test
    fun theSeamForgetsInAboutSixSecondsAndABreakdownHealsItSooner() {
        val seam = IceSeam(170L)
        repeat(10) { seam.deposit(0.5f + seam.offsetAt(0f), 0f, 1f) }
        val start = seam.exposure.sum()
        assertTrue(start > 0f, "a contact on the seam exposes it")
        repeat(360) { seam.advance(1f / 60f) }
        val after = seam.exposure.sum()
        assertTrue(after < 0.06f * start, "six seconds leak most of it: $start became $after")
        val healed = IceSeam(170L)
        repeat(10) { healed.deposit(0.5f + healed.offsetAt(0f), 0f, 1f) }
        healed.heal()
        healed.deposit(0.5f + healed.offsetAt(0f), 0f, 1f)
        repeat(60) { healed.advance(1f / 60f) }
        assertTrue(healed.exposure.sum() < 0.05f * start, "a breakdown heals the seam within a second")
    }

    @Test
    fun aContactFarFromTheSeamLeavesItAlone() {
        val seam = IceSeam(170L)
        seam.deposit(0.5f + seam.offsetAt(0f) + 0.3f, 0f, 1f)
        assertEquals(0f, seam.exposure.sum())
    }

    @Test
    fun theFaultIsTheBisectorOfTheSourcesInSharesOfTheScreen() {
        for ((width, height) in listOf(16f to 9f, 9f to 16f)) {
            val layout = IceLayout(170L)
            layout.update(width, height)
            val seam = IceSeam(170L)
            seam.slope = layout.faultSlope
            // Two points of the straight fault, with the seam's own offsets left out.
            val x0 = layout.xOf(seam.uFrom(0f, -0.3f), seam.vFrom(0f, -0.3f)) / layout.width
            val y0 = layout.yOf(seam.uFrom(0f, -0.3f), seam.vFrom(0f, -0.3f)) / layout.height
            val x1 = layout.xOf(seam.uFrom(0f, 0.3f), seam.vFrom(0f, 0.3f)) / layout.width
            val y1 = layout.yOf(seam.uFrom(0f, 0.3f), seam.vFrom(0f, 0.3f)) / layout.height
            val sx = (layout.bx - layout.ax) / layout.width
            val sy = (layout.by - layout.ay) / layout.height
            val dot = (x1 - x0) * sx + (y1 - y0) * sy
            assertTrue(abs(dot) < 1e-4f, "the fault meets the line of the sources square on a $width by $height screen, dot $dot")
        }
    }

    @Test
    fun theSourcesStayWithinTheirSeededReach() {
        val layout = IceLayout(170L)
        layout.update(16f, 9f)
        assertTrue(abs(layout.ax / layout.width - 0.215f) * layout.width <= IceLayout.MOST_OFFSET + 1e-5f)
        assertTrue(abs(layout.by / layout.height - 0.70f) * layout.height <= IceLayout.MOST_OFFSET + 1e-5f)
        layout.update(9f, 16f)
        assertTrue(abs(layout.ax / layout.width - 0.31f) * layout.width <= IceLayout.MOST_OFFSET + 1e-5f)
        assertTrue(abs(layout.by / layout.height - 0.78f) * layout.height <= IceLayout.MOST_OFFSET + 1e-5f)
    }

    @Test
    fun theBrightContactNeverReadsAsAThirdSource() {
        assertTrue(ThinIce.HEAD_GLOW < ThinIce.GLOW_RADIUS / 4f, "a contact's glow is far smaller than a source's")
        assertTrue(ThinIce.HEAD_RADIUS <= ThinIce.PIN_RADIUS, "a contact's core is no bigger than a pin")
    }

    @Test
    fun everyHitStartsARingAndAnImpulse() {
        val ice = ThinIce()
        var fronts = 0
        var impulses = 0
        RenderHarness.forEachFrameOf(ice, 64, 36, 130, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step) }) { _, step ->
            if (step == 129) {
                fronts = ice.fronts.activeCount(0)
                impulses = ice.impulseCount
            }
        }
        assertEquals(3, fronts, "three low hits ring source A three times")
        assertTrue(impulses >= 3, "each hit reaches the shared impulses, had $impulses")
        assertEquals(0, ice.fronts.activeCount(1), "low hits never ring source B")
    }

    @Test
    fun ringsBornABeatApartSitTheSameDistanceApart() {
        val ice = ThinIce()
        var radii = emptyList<Float>()
        RenderHarness.forEachFrameOf(ice, 64, 36, 150, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step) }) { _, step ->
            if (step == 149) radii = ice.fronts.radiiOf(0)
        }
        assertEquals(3, radii.size, "three kicks draw three rings, had $radii")
        val first = radii[1] - radii[0]
        val second = radii[2] - radii[1]
        assertTrue(first > 0.01f && abs(first - second) < 0.02f * first + 1e-4f, "even rings: gaps $first and $second")
    }

    @Test
    fun aTurnOfTheScreenKeepsTheRingsAndMovesTheSources() {
        val ice = ThinIce()
        val scope = CanvasDrawScope()
        var step = 0
        fun draw(width: Int, height: Int) {
            val state = VizRenderState(InjectedFrames.frame(VizDriver.LowHit, step), step / 60f, 1f / 60f, VizPalette.Prism)
            val bitmap = ImageBitmap(width, height)
            scope.draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) { drawComposedFrame(ice, state, null) }
            step++
        }
        ice.restart()
        repeat(100) { draw(160, 90) }
        val radii = ice.fronts.radiiOf(0)
        assertTrue(radii.isNotEmpty())
        // The turn is drawn at the same instant, so only the shape of the screen changes.
        step--
        draw(90, 160)
        assertEquals(radii, ice.fronts.radiiOf(0), "the radii in units of L survive the turn")
        assertTrue(abs(ice.layout.ax / ice.layout.width - 0.31f) * ice.layout.width <= IceLayout.MOST_OFFSET + 1e-5f,
            "source A moved to its portrait place")
    }

    @Test
    fun silenceHoldsTheIceStill() {
        var previous: IntArray? = null
        var change = 0f
        var counted = 0
        RenderHarness.forEachFrame(ThinIce(), 160, 90, 180, VizPalette.Prism, RenderHarness.Song.Silence) { bitmap, step ->
            val pixels = IntArray(160 * 90)
            bitmap.readPixels(pixels)
            if (step >= 60) {
                previous?.let { old ->
                    change += old.indices.sumOf { abs(luma(old[it]) - luma(pixels[it])).toDouble() }.toFloat() / pixels.size
                    counted++
                }
            }
            previous = pixels
        }
        val mean = change / counted.coerceAtLeast(1)
        assertTrue(mean < 0.0005f, "the ice holds still in silence, changed $mean")
    }

    @Test
    fun aMorphTurnsTheLightAndABirthRevealsABranchWhereContactsGathered() {
        val ice = ThinIce()
        val before = ice.lightDirection
        var turned = false
        // The harness restarts the drawing first, so the morph comes with the first frame.
        RenderHarness.forEachFrameOf(ice, 64, 36, 120, VizPalette.Prism, source = { step -> InjectedFrames.frame(null, step) },
            beforeDraw = { if (!turned) { turned = true; ice.morph() } }) { _, _ -> }
        assertTrue(abs(ice.lightDirection - before) > 0.3f, "the grazing light turned from $before to ${ice.lightDirection}")
        val bin = IceSeam.BINS / 5
        val b = -IceSeam.SPAN + (bin + 0.5f) * 2f * IceSeam.SPAN / IceSeam.BINS
        repeat(10) { ice.seam.deposit(ice.seam.uFrom(ice.seam.offsetAt(b), b), ice.seam.vFrom(ice.seam.offsetAt(b), b), 1f) }
        ice.birth()
        assertEquals(1, ice.revealedBranches)
    }

    @Test
    fun theLivelySongDrawsRingsAndFrostWithoutBlowingOut() {
        var ink = 0f
        var blown = 0f
        RenderHarness.forEachFrame(ThinIce(), 320, 180, 120, VizPalette.Prism, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 60) return@forEachFrame
            val pixels = IntArray(320 * 180)
            bitmap.readPixels(pixels)
            ink = maxOf(ink, pixels.count { luma(it) > 0.2f } / pixels.size.toFloat())
            blown = maxOf(blown, pixels.count { luma(it) > 0.97f } / pixels.size.toFloat())
        }
        println("thin ice: ink $ink, blown $blown")
        assertTrue(ink > 0.01f, "the rings and the frost put ink down, had $ink")
        assertTrue(blown < 0.01f, "only fine contacts are near white, had $blown")
    }

    @Test
    fun thinIceHasItsOwnArtistLook() {
        assertTrue(ThinIce().artistLook === IcePaint.LOOK)
        assertEquals(0xFF061320.toInt(), IcePaint.LOOK.background.toArgb())
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f
}
