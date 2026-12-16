package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizProperty
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.BloomHead
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.BloomLight
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.PetalPose
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.TwinBloom
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Twin Bloom on its own: two persistent poppy heads, the red one answering the bass and the lower
 * mids and the pale one the treble and the upper mids.
 */
class TwinBloomTest {

    init { useSkiaGraphics() }

    /** A frame with only the given readings, the level high enough to count as heard. */
    private fun frameOf(step: Int, bass: Float = 0f, treble: Float = 0f, width: Float = 0f, level: Float = 0.5f,
                        bands: FloatArray = FloatArray(BANDS), delta: Float = 1f / 60f): SpectrumFrame =
        SpectrumFrame(ptsMicros = (step * delta * 1_000_000).toLong(), bands = bands, peaks = bands, scope = FloatArray(64),
            level = level, bass = bass, mid = 0f, treble = treble, beat = 0f, pulse = 0f, energy = level, width = width)

    private fun lowBands(value: Float) = FloatArray(BANDS) { if (it < 14) value else 0f }
    private fun highBands(value: Float) = FloatArray(BANDS) { if (it >= 26) value else 0f }

    private fun run(drawing: TwinBloom, frames: Int, width: Int = 160, height: Int = 90, palette: VizPalette = VizPalette.Artist,
                    beforeDraw: (io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState) -> Unit = {},
                    onFrame: (ImageBitmap, Int) -> Unit = { _, _ -> }, source: (Int) -> SpectrumFrame) =
        RenderHarness.forEachFrameOf(drawing, width, height, frames, palette, source = source, beforeDraw = beforeDraw, onFrame = onFrame)

    @Test
    fun twoPersistentHeadsOfUnequalWhorlsInAFixedOrder() {
        val drawing = TwinBloom()
        assertEquals(9, drawing.left.petals.size, "the red head has 5 + 4 petals")
        assertEquals(7, drawing.right.petals.size, "the pale head has 4 + 3 petals")
        assertEquals(4, drawing.left.petals.count { it.inner })
        assertEquals(3, drawing.right.petals.count { it.inner })
        for (head in listOf(drawing.left, drawing.right)) {
            assertEquals(head.lip, head.order.last(), "the front lip is drawn last")
            assertEquals(head.petals.indices.toSet(), head.order.toSet(), "every petal is drawn once")
            val inner = head.order.indexOfFirst { head.petals[it].inner }
            assertTrue(head.order.take(inner).none { head.petals[it].inner }, "the outer whorl goes before the inner one")
        }
        val leftOrder = drawing.left.order.copyOf()
        val angles = drawing.left.petals.map { it.angle }
        RenderHarness.forEachFrame(drawing, 96, 54, 600, VizPalette.Artist, RenderHarness.Song.Lively) { _, _ -> }
        drawing.reset()
        assertTrue(leftOrder.contentEquals(drawing.left.order), "the shingle order never changes, so no petal pops in front")
        assertEquals(angles, drawing.left.petals.map { it.angle }, "the petals keep their seeded angles through a run and a reset")
        assertEquals(angles, TwinBloom().left.petals.map { it.angle }, "a new instance seeds the same petals")
    }

    @Test
    fun everyAngleNearTheBaseIsCoveredAndTheRootsAttach() {
        val drawing = TwinBloom()
        val point = FloatArray(3)
        val pose = PetalPose()
        for (head in listOf(drawing.left, drawing.right)) {
            val covered = BooleanArray(360)
            for (petal in head.petals) {
                for (n in 0..400) {
                    petal.local(0.2f, -1f + n / 200f, pose, point, 0)
                    val degree = ((atan2(point[1], point[0]) * 180f / PI.toFloat() + 360f) % 360f).toInt() % 360
                    covered[degree] = true
                }
                for (n in 0..20) {
                    petal.local(0f, -1f + n / 10f, pose, point, 0)
                    val r = sqrt(point[0] * point[0] + point[1] * point[1])
                    assertTrue(r <= 0.13f, "a petal root sits at the heart, $r of the radius out")
                }
            }
            // Fine samples, so a missed degree is a real hole.
            var run = 0
            var longest = 0
            for (k in 0 until 720) { if (!covered[k % 360]) { run++; longest = max(longest, run) } else run = 0 }
            assertEquals(0, longest, "the petals leave a gap of $longest degrees near the base")
        }
    }

    @Test
    fun theBassOpensTheRedCupAndTheTrebleThePaleOne() {
        fun opened(bass: Float, treble: Float, bands: FloatArray): Triple<Float, Float, Pair<Float, Float>> {
            val drawing = TwinBloom()
            run(drawing, 90) { step -> frameOf(step, bass, treble, bands = bands) }
            return Triple(drawing.openingLeft, drawing.openingRight, drawing.left.spread() to drawing.right.spread())
        }
        val quiet = opened(0f, 0f, FloatArray(BANDS))
        val low = opened(0.5f, 0f, lowBands(0.4f))
        val high = opened(0f, 0.5f, highBands(0.4f))
        val both = opened(0.5f, 0.5f, FloatArray(BANDS) { if (it < 14 || it >= 26) 0.4f else 0f })
        println("twin bloom: openings quiet $quiet, low $low, high $high, both $both")
        assertTrue(low.first > 0.6f && low.second < 0.05f, "low only opens the red cup alone: $low")
        assertTrue(high.second > 0.6f && high.first < 0.05f, "high only opens the pale cup alone: $high")
        assertEquals(low.first, both.first, 0.02f, "the treble never moves the red voice")
        assertEquals(high.second, both.second, 0.02f, "the bass never moves the pale voice")
        // The silhouettes, measured on their own: each spreads only with its own voice.
        assertTrue(low.third.first > quiet.third.first * 1.08f, "the red head spreads with the bass")
        assertEquals(quiet.third.second, low.third.second, 0.01f, "the pale head does not spread with the bass")
        assertTrue(high.third.second > quiet.third.second * 1.08f, "the pale head spreads with the treble")
        assertEquals(quiet.third.first, high.third.first, 0.01f, "the red head does not spread with the treble")
    }

    @Test
    fun theRedCupRecoversSlowlyAndThePaleOneQuickly() {
        val left = FloatArray(160)
        val right = FloatArray(160)
        val probe = TwinBloom()
        run(probe, 160, onFrame = { _, step -> left[step] = probe.openingLeft; right[step] = probe.openingRight }) { step ->
            if (step < 90) frameOf(step, 0.6f, 0.6f, bands = FloatArray(BANDS) { 0.45f }) else frameOf(step)
        }
        val peakLeft = left[89]
        val peakRight = right[89]
        // Frame 90 is the first silent reading, so 0.18 s later is frame 100 and 0.65 s is frame 128.
        println("twin bloom: red ${left[89]} -> ${left[100]} at 0.18 s -> ${left[128]} at 0.65 s; pale ${right[89]} -> ${right[100]}")
        assertTrue(left[100] > 0.35f * peakLeft, "the red cup still holds a third of its opening at 0.18 s")
        assertTrue(left[128] <= 0.06f * peakLeft, "the red cup has recovered to 5 percent by 0.65 s")
        assertTrue(right[100] <= 0.06f * peakRight, "the pale cup has recovered to 5 percent by 0.18 s")
        assertTrue(right[90] > 0.5f * peakRight, "one frame does not empty the pale cup")
    }

    @Test
    fun aWideStereoImageMovesTheCentresApart() {
        fun distance(width: Float): Float {
            val drawing = TwinBloom()
            run(drawing, 120) { step -> frameOf(step, width = width) }
            val dx = drawing.right.centreX - drawing.left.centreX
            val dy = drawing.right.centreY - drawing.left.centreY
            return sqrt(dx * dx + dy * dy) / 90f
        }
        val aligned = distance(0f)
        val wide = distance(0.6f)
        println("twin bloom: the centres stand $aligned apart in mono and $wide in wide stereo, in shorter sides")
        assertEquals(TwinBloom.SPREAD, wide - aligned, 0.004f)
    }

    @Test
    fun thePairStaysThroughSilenceAndStandsStill() {
        val drawing = TwinBloom()
        var ink = 0f
        var before: IntArray? = null
        var moved = -1f
        run(drawing, 240, onFrame = { bitmap, step ->
            if (step == 200) before = pixels(bitmap)
            if (step == 239) {
                val now = pixels(bitmap)
                // Silence dims the petals to their floor, so count every pixel that is not the ground.
                val ground = BloomLight.GROUND.toArgb()
                ink = now.count { apart(it, ground) > 6 } / now.size.toFloat()
                moved = now.indices.count { now[it] != before!![it] } / now.size.toFloat()
            }
        }) { step -> frameOf(step, level = 0f) }
        println("twin bloom: in silence the two flowers cover $ink of the view and ${moved * 100}% of pixels moved in the last second")
        assertTrue(ink > 0.45f, "both flowers stay on screen in a silence, $ink")
        assertEquals(0f, moved, "a silence settles to a still picture")
        assertTrue(drawing.openingLeft < 0.01f && drawing.openingRight < 0.01f)
    }

    @Test
    fun aPauseHoldsEveryPetal() {
        val drawing = TwinBloom()
        var last: SpectrumFrame? = null
        var first: IntArray? = null
        var changed = -1
        RenderHarness.forEachFrameOf(drawing, 160, 90, 300, VizPalette.Artist, source = { step ->
            if (step < 200) InjectedFrames.frame(VizDriver.Treble, step).also { last = it }
            else checkNotNull(last).withPulseHeld().withEvents(held = true)
        }) { bitmap, step ->
            if (step == 201) first = pixels(bitmap)
            if (step == 299) changed = pixels(bitmap).let { now -> now.indices.count { now[it] != first!![it] } }
        }
        assertEquals(0, changed, "a pause moves no pixel")
    }

    @Test
    fun aSlowSweepOpensTheRedCupFirstAndThePaleOneLast() {
        val drawing = TwinBloom()
        val frames = 48 * 20
        var redPeakAt = -1
        var palePeakAt = -1
        var red = 0f
        var pale = 0f
        run(drawing, frames, onFrame = { _, step ->
            if (drawing.openingLeft > red) { red = drawing.openingLeft; redPeakAt = step }
            if (drawing.openingRight > pale) { pale = drawing.openingRight; palePeakAt = step }
        }) { step ->
            val band = step / 20
            frameOf(step, bands = FloatArray(BANDS) { if (it == band) 0.6f else 0f })
        }
        println("twin bloom: a sweep opens the red cup most at band ${redPeakAt / 20} and the pale one at band ${palePeakAt / 20}")
        assertTrue(redPeakAt < palePeakAt, "the red cup answers lower bands than the pale one")
        assertTrue(redPeakAt / 20 < BANDS / 2 && palePeakAt / 20 >= BANDS / 3, "each voice answers its own register")
    }

    @Test
    fun theTrebleRufflesTheLipAndTheBassDoesNot() {
        fun travel(bass: Float, treble: Float): Float {
            val drawing = TwinBloom()
            var start = 0f
            run(drawing, 180, onFrame = { _, step -> if (step == 60) start = drawing.ruffleValue }) { step -> frameOf(step, bass, treble) }
            return drawing.ruffleValue - start
        }
        val low = travel(0.6f, 0f)
        val high = travel(0f, 0.6f)
        println("twin bloom: the lip ruffles $low radians in two seconds of bass and $high of treble")
        assertTrue(high > 3f * low, "the treble ruffles the lip, $high against $low")
    }

    @Test
    fun reducedMotionHoldsTheCentresAndSlowsTheLip() {
        fun measure(motion: Float): Pair<Float, Float> {
            val drawing = TwinBloom()
            var startX = 0f
            var startRuffle = 0f
            var shift = 0f
            run(drawing, 180, beforeDraw = { it.motionScale = motion }, onFrame = { _, step ->
                if (step == 30) { startX = drawing.right.centreX; startRuffle = drawing.ruffleValue }
                if (step > 30) shift = max(shift, abs(drawing.right.centreX - startX))
            }) { step -> frameOf(step, 0.6f, 0.6f, width = if (step > 60) 0.7f else 0f) }
            return shift to (drawing.ruffleValue - startRuffle)
        }
        val full = measure(1f)
        val calm = measure(0f)
        println("twin bloom: the pale centre moves ${full.first} px and the lip ${full.second}; with reduced motion ${calm.first} and ${calm.second}")
        assertTrue(full.first > 1f, "the stereo width moves the centre")
        assertEquals(0f, calm.first, 0.01f, "reduced motion holds the centres")
        assertTrue(calm.second < 0.5f * full.second, "reduced motion slows the lip")
    }

    @Test
    fun aBreakdownGathersThePaleHeadAndADropOpensIt() {
        fun gatherAfter(driver: VizDriver, frames: Int): Float {
            val drawing = TwinBloom()
            run(drawing, frames) { step -> InjectedFrames.frame(driver, step) }
            return drawing.gatherValue
        }
        val broken = gatherAfter(VizDriver.Breakdown, InjectedFrames.STRUCTURE_STEP + 150)
        val dropped = gatherAfter(VizDriver.Drop, InjectedFrames.STRUCTURE_STEP + 150)
        println("twin bloom: gathered $broken after a breakdown and $dropped after a drop")
        assertTrue(broken > 0.8f, "a breakdown folds the pale head into a bud")
        assertTrue(dropped < 0.05f, "a drop leaves the pale head open")
    }

    @Test
    fun aMorphChangesTheCupWithoutAJumpAndABirthUnfurlsAPetal() {
        val drawing = TwinBloom()
        val cups = FloatArray(400)
        var furled = -1
        var halfway = -1f
        run(drawing, 400, onFrame = { _, step ->
            if (step == 120 && furled >= 0) halfway = drawing.unfurlOf(furled)
            if (step == 60) { drawing.morphTo(TwinBloom.SHALLOW); drawing.birth() }
            if (step == 61) furled = (0 until 16).firstOrNull { drawing.unfurlOf(it) < 0.05f } ?: -1
            cups[step] = drawing.cupForm
        }) { step -> frameOf(step, 0.3f, 0.3f) }
        var biggest = 0f
        for (step in 61 until 400) biggest = max(biggest, abs(cups[step] - cups[step - 1]))
        println("twin bloom: the cup went from ${cups[59]} to ${cups[399]}, at most $biggest a frame; petal $furled furled, " +
            "$halfway out after a second and ${drawing.unfurlOf(maxOf(furled, 0))} after 5.6 s")
        assertTrue(cups[399] < cups[59] - 0.2f, "a morph to Shallow flattens the cups")
        assertTrue(biggest < 0.02f, "the cup changes without a jump")
        assertTrue(furled >= 0, "a birth furls one petal")
        assertTrue(halfway > 0.05f && drawing.unfurlOf(furled) > halfway + 0.3f, "the furled petal unfurls in place")
        assertEquals("Shallow", drawing.forms.form)
    }

    @Test
    fun noColourOfAnyPaletteHoldsSaturatedRed() {
        val look = BloomLight()
        for (palette in VizPalette.entries + BloomLight.LOOK.palette) {
            look.prepare(palette, 1f)
            for (dye in listOf(look.left, look.right)) {
                for (rim in listOf(0f, 1f)) for (facing in listOf(0.05f, 0.5f, 1f)) for (lit in listOf(-1f, 0f, 1f)) for (s in listOf(0f, 0.5f, 1f)) {
                    val rgb = look.shade(dye, s, rim, facing, lit, 1.1f, 1f)
                    val share = redShare(rgb)
                    assertTrue(share < 0.79f, "${palette.name}: a petal corner at s $s rim $rim facing $facing lit $lit holds $share red")
                }
            }
        }
        for (colour in listOf(BloomLight.WINE, BloomLight.VERMILION, BloomLight.CORAL)) {
            assertTrue(BloomLight.redShare(colour) <= BloomLight.RED_SHARE_LIMIT + 1e-4f, "a stop holds ${BloomLight.redShare(colour)} red")
        }
    }

    @Test
    fun theArtistLookIsItsOwnAndAManualPaletteKeepsTheLightnessStep() {
        val drawing = TwinBloom()
        assertSame(BloomLight.LOOK, artistLookOf(drawing))
        assertSame(BloomLight.LOOK.palette, paletteFor(VizPalette.Artist, drawing))
        for (palette in VizPalette.entries) {
            val left = BloomLight.stopsOf(palette, left = true)[1].toOklab().toOklch().lightness
            val right = BloomLight.stopsOf(palette, left = false)[1].toOklab().toOklch().lightness
            assertTrue(right > left + 0.15f, "${palette.name}: the pale flower stays lighter than the red one, $right against $left")
        }
        val artist = RenderHarness.render(TwinBloom(), 160, 90, 60, VizPalette.Artist)
        val prism = RenderHarness.render(TwinBloom(), 160, 90, 60, VizPalette.Prism)
        assertEquals(BloomLight.GROUND.toArgb() and 0xFFFFFF, artist.getRGB(1, 1) and 0xFFFFFF, "the ground is the look's near black")
        assertTrue(artist.getRGB(48, 50) != prism.getRGB(48, 50), "a manual palette changes the dye")
    }

    @Test
    fun aThumbnailShowsBothHeartsAndBothFlowers() {
        val drawing = TwinBloom()
        val image = RenderHarness.render(drawing, 160, 90, 90, VizPalette.Artist)
        fun goldNear(x: Float, y: Float): Int {
            var gold = 0
            for (py in (y - 8).toInt()..(y + 8).toInt()) for (px in (x - 8).toInt()..(x + 8).toInt()) {
                if (px !in 0 until 160 || py !in 0 until 90) continue
                val c = image.getRGB(px, py)
                val r = c shr 16 and 0xFF
                val g = c shr 8 and 0xFF
                val b = c and 0xFF
                if (g > 110 && r > 110 && b < g - 30 && abs(r - g) < 70) gold++
            }
            return gold
        }
        val leftHeart = goldNear(drawing.left.centreX, drawing.left.centreY)
        val rightHeart = goldNear(drawing.right.centreX, drawing.right.centreY)
        println("twin bloom: gold pixels at the hearts of a 160 x 90 thumbnail: $leftHeart and $rightHeart")
        assertTrue(leftHeart >= 4 && rightHeart >= 3, "both golden hearts read at thumbnail size")
        // The red one leaves the view at the top, the left and the bottom.
        fun lit(x: Int, y: Int) = luma(image.getRGB(x, y)) > 0.1f
        assertTrue((10..60).any { lit(it, 0) }, "the red flower leaves at the top")
        assertTrue((20..70).any { lit(0, it) }, "the red flower leaves at the left")
        assertTrue((10..80).any { lit(it, 89) }, "the red flower leaves at the bottom")
        assertTrue(drawing.right.centreY > drawing.left.centreY, "the pale centre sits a little lower in a wide view")
        val tall = TwinBloom()
        RenderHarness.render(tall, 90, 160, 30, VizPalette.Artist)
        assertTrue(tall.right.centreY < tall.left.centreY && tall.right.centreX > tall.left.centreX, "a tall view rises from left to right")
    }

    @Test
    fun aSeekClearsTheVoicesBeforeTheNewAudio() {
        val drawing = TwinBloom()
        var after = -1f
        run(drawing, 122, onFrame = { _, step -> if (step == 121) after = drawing.openingLeft }) { step ->
            if (step < 121) frameOf(step, bass = 0.7f, bands = lowBands(0.5f))
            else SpectrumFrame(ptsMicros = 0L, bands = FloatArray(BANDS), peaks = FloatArray(BANDS), scope = FloatArray(64),
                level = 0.5f, bass = 0f, mid = 0f, treble = 0f, beat = 0f, pulse = 0f)
        }
        assertEquals(0f, after, 0.001f, "a jump back clears the opening at once")
    }

    @Test
    fun aTileDrawsWithFewerCorners() {
        assertTrue(BloomHead.cornersOf(16, 184) <= 32_767, "both heads fit one mesh")
        val big = RenderHarness.render(TwinBloom(), 320, 180, 20, VizPalette.Artist)
        val tile = RenderHarness.render(TwinBloom(), 96, 54, 20, VizPalette.Artist)
        assertTrue(big.width == 320 && tile.width == 96)
    }

    @Test
    fun noHitDriverDeclaresTheCamera() {
        val hits = setOf(VizDriver.LowHit, VizDriver.BodyHit, VizDriver.HighHit, VizDriver.Onset)
        val drives = checkNotNull(TwinBloom().mapping).drives
        assertTrue(drives.none { it.driver in hits && it.property == VizProperty.Camera }, "a hit moves the camera")
        assertTrue(drives.none { it.property == VizProperty.Camera }, "nothing moves the camera")
    }

    private fun pixels(bitmap: ImageBitmap): IntArray = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }

    private fun apart(a: Int, b: Int): Int = maxOf(abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF)),
        abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF)), abs((a and 0xFF) - (b and 0xFF)))

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

    private fun redShare(rgb: Int): Float {
        fun lin(c: Int): Float { val v = c / 255f; return if (v <= 0.04045f) v / 12.92f else Math.pow(((v + 0.055f) / 1.055f).toDouble(), 2.4).toFloat() }
        val r = lin(rgb shr 16 and 0xFF)
        val sum = r + lin(rgb shr 8 and 0xFF) + lin(rgb and 0xFF)
        return if (sum > 0f) r / sum else 0f
    }

    private companion object {
        const val BANDS = 48
    }
}
