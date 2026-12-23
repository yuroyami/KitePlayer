package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.RenderHarness.toBufferedImage
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioEventDelivery
import io.github.yuroyami.kiteplayer.audioviz.readings.DeliveredAudioEvent
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Glitch
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchGeometry
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.GlitchScene
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a viewer sees of Glitch, rendered off screen the way the window renders it. */
class GlitchRenderTest {
    init { useSkiaGraphics() }

    private val directory = File("build/glitch-preview").apply { mkdirs() }

    @Test
    fun aDenseSignalShowsYellowFieldsAroundABlackCentreAndAWhiteTrace() {
        val drawing = Glitch()
        val image = render(drawing, WIDTH, HEIGHT, 150, keep = { it == 149 }) { GlitchFrames.frame(it, DENSE, WAVE) }.getValue(149)
        ImageIO.write(image, "png", File(directory, "dense.png"))
        val g = drawing.geometry
        // The centre band is black but for the white trace: no yellow strays into it.
        var white = 0
        var yellowInside = 0
        for (y in g.centreTop.toInt() until g.centreBottom.toInt()) for (x in 0 until WIDTH) {
            val p = image.getRGB(x, y)
            // The trace is white, dimmed when it is dense enough to flash, so count neutral light.
            val r = p shr 16 and 0xFF
            val gr = p shr 8 and 0xFF
            val b = p and 0xFF
            if (luma(p) > 0.25f && maxOf(r, gr, b) - minOf(r, gr, b) < 40) white++
            if (isYellow(p)) yellowInside++
        }
        assertTrue(white > WIDTH / 2, "the trace runs across the centre: $white white pixels")
        assertEquals(0, yellowInside, "yellow strays into the centre band")
        // The outer fields are mostly acid yellow, with dark lines between the tracks.
        var yellow = 0
        var dark = 0
        var outer = 0
        for (y in 0 until HEIGHT) {
            if (y >= g.centreTop && y < g.centreBottom) continue
            for (x in 0 until WIDTH) {
                val p = image.getRGB(x, y)
                outer++
                if (isYellow(p)) yellow++
                // A separator is a thin line well under the yellow's light, not always black.
                if (luma(p) < 0.6f * luma(0xFFF7F207.toInt())) dark++
            }
        }
        println("glitch dense: yellow ${yellow * 100 / outer} percent and dark ${dark * 100 / outer} percent of the fields")
        assertTrue(yellow > outer / 2, "a dense signal fills the fields with yellow: ${yellow * 100 / outer} percent")
        assertTrue(dark > outer / 6, "the dark lines between the tracks stay: ${dark * 100 / outer} percent dim")
    }

    @Test
    fun aQuietSignalLeavesThinOliveTracesOnBlack() {
        val quiet = FloatArray(BAND_COUNT) { 0.09f + 0.02f * sin(it * 0.7f) }
        val image = render(Glitch(), WIDTH, HEIGHT, 150, keep = { it == 149 }) { GlitchFrames.frame(it, quiet, WAVE) }.getValue(149)
        val loud = render(Glitch(), WIDTH, HEIGHT, 150, keep = { it == 149 }) { GlitchFrames.frame(it, DENSE, WAVE) }.getValue(149)
        ImageIO.write(image, "png", File(directory, "quiet.png"))
        val quietLight = meanLuma(image)
        val loudLight = meanLuma(loud)
        assertTrue(quietLight < loudLight * 0.5f, "quiet music is far dimmer: $quietLight against $loudLight")
        var yellow = 0
        for (p in pixels(image)) if (isYellow(p)) yellow++
        assertTrue(yellow < image.width * image.height / 20, "a quiet signal shows no yellow plate: $yellow yellow pixels")
    }

    @Test
    fun aLowToneAndAHighToneLightDifferentColumns() {
        val low = FloatArray(BAND_COUNT) { if (it < BAND_COUNT / 5) 0.6f else 0f }
        val high = FloatArray(BAND_COUNT) { if (it >= BAND_COUNT * 4 / 5) 0.6f else 0f }
        val a = render(Glitch(), WIDTH, HEIGHT, 120, keep = { it == 119 }) { GlitchFrames.frame(it, low, WAVE) }.getValue(119)
        val b = render(Glitch(), WIDTH, HEIGHT, 120, keep = { it == 119 }) { GlitchFrames.frame(it, high, WAVE) }.getValue(119)
        assertTrue(litShare(a, 0, WIDTH / 4) > litShare(a, WIDTH * 3 / 4, WIDTH), "a low tone lights the left")
        assertTrue(litShare(b, WIDTH * 3 / 4, WIDTH) > litShare(b, 0, WIDTH / 4), "a high tone lights the right")
    }

    @Test
    fun aBodyHitTearsTheOuterFieldsAndTheCentreStaysExactlyTheSame() {
        val hitAt = 60
        val torn = Glitch()
        val tornImages = render(torn, WIDTH, HEIGHT, hitAt + 10, keep = { true }) {
            GlitchFrames.frame(it, DENSE, WAVE, hits = if (it == hitAt) listOf(AudioEventKind.BodyTransient to 0.95f) else emptyList())
        }
        val clean = render(Glitch(), WIDTH, HEIGHT, hitAt + 10, keep = { true }) { GlitchFrames.frame(it, DENSE, WAVE) }
        ImageIO.write(tornImages.getValue(hitAt), "png", File(directory, "tear.png"))
        val g = torn.geometry
        for (step in hitAt - 1 until hitAt + 10) {
            assertContentEquals(rows(clean.getValue(step), g.centreTop.toInt(), g.centreBottom.toInt()),
                rows(tornImages.getValue(step), g.centreTop.toInt(), g.centreBottom.toInt()), "the centre band changed at step $step")
        }
        // The first visible shift is on the frame that delivered the hit.
        val shifted = differingRows(clean.getValue(hitAt), tornImages.getValue(hitAt))
        println("glitch tear: $shifted rows shifted on the delivering frame")
        assertEquals(0, differingRows(clean.getValue(hitAt - 1), tornImages.getValue(hitAt - 1)), "nothing tears before the hit")
        // A strong hit tears a run of groups through both fields, so the break reads at a glance.
        val fields = HEIGHT - (g.centreBottom - g.centreTop).roundToInt()
        assertTrue(shifted >= fields / 2, "a strong hit tears most of both fields: $shifted rows of $fields")
        assertTrue(torn.scene.tearSteps, "a hit of 0.95 is a strong one")
        // The groups step: their torn pieces start at more than one place.
        val starts = tornStarts(clean.getValue(hitAt), tornImages.getValue(hitAt))
        assertTrue(starts.size >= 3, "the torn groups make a staggered edge: shifts $starts")
        // At 0.10 s the tear is gone and the picture is the clean one again.
        assertContentEquals(pixels(clean.getValue(hitAt + 6)), pixels(tornImages.getValue(hitAt + 6)), "the tear has not resolved at 0.10 s")
    }

    @Test
    fun theTearShowsOnTheDeliveringFrameAndRecoversAt30And120Hertz() {
        for (rate in listOf(30, 120)) {
            val hitAt = rate
            val drawing = Glitch()
            val shifts = ArrayList<Float>()
            render(drawing, WIDTH, HEIGHT, hitAt + rate / 5, rate = rate, keep = { false }, afterFrame = { step ->
                if (step >= hitAt) shifts += drawing.scene.tearShift
            }) { GlitchFrames.frame(it, DENSE, WAVE, rate = rate, hits = if (it == hitAt) listOf(AudioEventKind.BodyTransient to 0.8f) else emptyList()) }
            assertTrue(shifts.first() > 0.03f, "at $rate Hz the delivering frame shows the full shift, ${shifts.first()}")
            val recovered = (0.09f * rate).toInt() + 1
            assertTrue(shifts.drop(recovered).all { it == 0f }, "at $rate Hz the tear is still there after 0.09 s: $shifts")
        }
    }

    @Test
    fun aLockoutKeepsAFastFillToOneTearInAFifthOfASecond() {
        val drawing = Glitch()
        render(drawing, WIDTH, HEIGHT, 90, keep = { false }) {
            val hit = it == 60 || it == 66 || it == 72
            GlitchFrames.frame(it, DENSE, WAVE, hits = if (hit) listOf(AudioEventKind.BodyTransient to 0.8f) else emptyList())
        }
        assertEquals(1, drawing.scene.tears, "hits 0.1 s apart tore more than once")
    }

    @Test
    fun aSoftBodyHitDoesNotTear() {
        val drawing = Glitch()
        render(drawing, WIDTH, HEIGHT, 70, keep = { false }) {
            GlitchFrames.frame(it, DENSE, WAVE, hits = if (it == 60) listOf(AudioEventKind.BodyTransient to 0.15f) else emptyList())
        }
        assertEquals(0, drawing.scene.tears)
    }

    @Test
    fun aDropRollsOnlyTheOuterRowsAndEndsExactlyWhereItStarted() {
        val dropAt = 60
        val rolled = Glitch()
        val rolling = render(rolled, WIDTH, HEIGHT, dropAt + 40, keep = { true }) {
            GlitchFrames.frame(it, DENSE, WAVE, structure = if (it == dropAt) AudioEventKind.Drop else null)
        }
        // The same drop under reduced motion, which keeps the drop's birth and leaves out the roll.
        val still = render(Glitch(), WIDTH, HEIGHT, dropAt + 40, keep = { true }, beforeDraw = { it.motionScale = 0.5f }) {
            GlitchFrames.frame(it, DENSE, WAVE, structure = if (it == dropAt) AudioEventKind.Drop else null)
        }
        val g = rolled.geometry
        assertEquals(1, rolled.scene.rolls, "the drop started one roll")
        val middle = dropAt + 14
        assertTrue(differingRows(still.getValue(middle), rolling.getValue(middle)) > HEIGHT / 4, "the outer rows roll")
        for (step in dropAt until dropAt + 40) {
            assertContentEquals(rows(still.getValue(step), g.centreTop.toInt(), g.centreBottom.toInt()),
                rows(rolling.getValue(step), g.centreTop.toInt(), g.centreBottom.toInt()), "the roll reached the centre at step $step")
        }
        // 0.46 heard seconds later the roll has ended at an offset of exactly zero.
        assertContentEquals(pixels(still.getValue(dropAt + 35)), pixels(rolling.getValue(dropAt + 35)), "the roll did not end where it started")
    }

    @Test
    fun reducedMotionTearsOnlyALittleAndNeverRolls() {
        val drawing = Glitch()
        var shift = 0f
        render(drawing, WIDTH, HEIGHT, 80, keep = { false }, beforeDraw = { it.motionScale = 0.2f }, afterFrame = { step ->
            if (step == 60) shift = drawing.scene.tearShift
        }) {
            GlitchFrames.frame(it, DENSE, WAVE, hits = if (it == 60) listOf(AudioEventKind.BodyTransient to 0.9f) else emptyList(),
                structure = if (it == 70) AudioEventKind.Drop else null)
        }
        assertEquals(0, drawing.scene.rolls, "reduced motion rolled")
        assertTrue(shift > 0f, "the tear still registers")
    }

    @Test
    fun silenceSettlesIntoAStillPicture() {
        val images = render(Glitch(), 160, 90, 240, keep = { it == 200 || it == 239 }) { GlitchFrames.frame(it, if (it < 60) DENSE else ZERO, ZERO_WAVE, level = if (it < 60) 0.08f else 0f) }
        assertContentEquals(pixels(images.getValue(200)), pixels(images.getValue(239)), "silence keeps moving the picture")
    }

    @Test
    fun aPauseHoldsEveryPixel() {
        var last: SpectrumFrame? = null
        val images = render(Glitch(), 160, 90, 120, keep = { it == 90 || it == 119 }) { step ->
            if (step < 90) GlitchFrames.frame(step, DENSE, WAVE, hits = if (step == 89) listOf(AudioEventKind.BodyTransient to 0.9f) else emptyList()).also { last = it }
            else checkNotNull(last).withPulseHeld().withEvents(held = true)
        }
        assertContentEquals(pixels(images.getValue(90)), pixels(images.getValue(119)), "a pause moved the picture")
    }

    @Test
    fun aSeekClearsTheHistory() {
        val drawing = Glitch()
        val images = render(drawing, WIDTH, HEIGHT, 121, keep = { it == 120 }) { step ->
            // Loud music, then a jump back in time into a silence.
            if (step < 120) GlitchFrames.frame(step, DENSE, WAVE) else GlitchFrames.frame(0, ZERO, ZERO_WAVE)
        }
        val image = images.getValue(120)
        var yellow = 0
        for (p in pixels(image)) if (isYellow(p)) yellow++
        assertEquals(0, yellow, "the rows from before the seek still show")
    }

    @Test
    fun theDarkLinesBetweenTracksSurviveAtAThirdHalfAndFullScale() {
        for ((w, h) in listOf(139 to 78, 208 to 117, 416 to 234, 1280 to 720)) {
            val drawing = Glitch()
            val image = render(drawing, w, h, 90, keep = { it == 89 }) { GlitchFrames.frame(it, LOUD, WAVE) }.getValue(89)
            val g = drawing.geometry
            // Down one column of the upper field, the lit and the dark rows alternate once a track.
            var turns = 0
            var wasLit = false
            val x = w / 3
            // A separator may be a thin row of part coverage, so lit means near the column's brightest.
            val peak = (0 until g.centreTop.toInt()).maxOf { luma(image.getRGB(x, it)) }
            for (y in 0 until g.centreTop.toInt()) {
                val lit = luma(image.getRGB(x, y)) > 0.7f * peak
                if (lit && !wasLit) turns++
                wasLit = lit
            }
            println("glitch at ${w}x$h: ${g.tracksUp} tracks, $turns lit runs down one column, pitch ${g.spacing}")
            assertTrue(turns >= g.tracksUp * 3 / 4, "at ${w}x$h the tracks merge: $turns lit runs for ${g.tracksUp} tracks")
        }
    }

    @Test
    fun theTearsRedIsAThinEdgeOnly() {
        val hitAt = 60
        val image = render(Glitch(), WIDTH, HEIGHT, hitAt + 1, keep = { it == hitAt }) {
            GlitchFrames.frame(it, LOUD, WAVE, hits = if (it == hitAt) listOf(AudioEventKind.BodyTransient to 1f) else emptyList())
        }.getValue(hitAt)
        var red = 0
        var widest = 0
        for (y in 0 until image.height) {
            var inRow = 0
            for (x in 0 until image.width) {
                val p = image.getRGB(x, y)
                val r = p shr 16 and 0xFF
                val gr = p shr 8 and 0xFF
                val b = p and 0xFF
                if (r > 150 && gr < 100 && b < 100) inRow++
            }
            red += inRow
            widest = maxOf(widest, inRow)
        }
        // The red is an edge under 0.007 of the shorter side in every row: two pixels at this size.
        assertTrue(red > 0, "a hard hit shows its red edge")
        assertTrue(widest <= 2, "the red edge is $widest pixels wide in one row")
    }

    @Test
    fun theArtistLookHasItsOwnColoursAndAnotherPaletteChangesThem() {
        val drawing = Glitch()
        assertEquals(GlitchGeometry.ACID, drawing.artistLook.mid)
        val artist = render(Glitch(), 160, 90, 90, palette = VizPalette.Artist, keep = { it == 89 }) { GlitchFrames.frame(it, DENSE, WAVE) }.getValue(89)
        val fire = render(Glitch(), 160, 90, 90, palette = VizPalette.Fire, keep = { it == 89 }) { GlitchFrames.frame(it, DENSE, WAVE) }.getValue(89)
        var yellow = 0
        for (p in pixels(artist)) if (isYellow(p)) yellow++
        assertTrue(yellow > 160 * 90 / 4, "Artist shows acid yellow fields")
        assertTrue(pixels(artist).zip(pixels(fire)).count { (a, b) -> a != b } > 160 * 90 / 4, "Fire changes the colours")
    }

    @Test
    fun theGuardDimsTheWholePicture() {
        fun mean(light: Float): Float {
            val image = render(Glitch(), 160, 90, 60, keep = { it == 59 }, beforeDraw = { it.lightScale = light }) { GlitchFrames.frame(it, DENSE, WAVE) }.getValue(59)
            return meanLuma(image)
        }
        val full = mean(1f)
        val quarter = mean(0.25f)
        assertTrue(quarter <= full * 0.4f, "a quarter of the light gives $quarter against $full")
    }
}

/** Frames built by hand for Glitch, so two renders differ only by what a test changes. */
internal object GlitchFrames {
    fun frame(
        step: Int,
        bands: FloatArray,
        scope: FloatArray = FloatArray(256),
        hits: List<Pair<AudioEventKind, Float>> = emptyList(),
        structure: AudioEventKind? = null,
        rate: Int = 60,
        level: Float = 0.08f,
    ): SpectrumFrame {
        val pts = step * 1_000_000L / rate
        val events = ArrayList<DeliveredAudioEvent>()
        for ((kind, strength) in hits) {
            events += DeliveredAudioEvent(AudioEvent(Generation.Initial, 0L, step.toLong(),
                AudioDetection(kind, pts, pts, strength, 0.9f, 0.5f), AudioEventSource.LiveTransient), 0L)
        }
        if (structure != null) {
            events += DeliveredAudioEvent(AudioEvent(Generation.Initial, 0L, step.toLong(),
                AudioDetection(structure, pts, pts, 0.7f, 0.8f, 0.5f), AudioEventSource.LiveStructure), 0L)
        }
        return SpectrumFrame(
            ptsMicros = pts, bands = bands, peaks = bands, scope = scope,
            level = level, bass = 0.3f, mid = 0.3f, treble = 0.3f, beat = 0f, pulse = 0f,
            mood = 0.5f, density = 0.4f,
            events = AudioEventDelivery(Generation.Initial, 0L, pts, events.toTypedArray()),
        )
    }
}

private const val WIDTH = 416
private const val HEIGHT = 234

/** A broad dense signal with a few dark bands, as the scripted capture plays it. */
private val DENSE = FloatArray(BAND_COUNT) { if (it == 7 || it == 18 || it == 29) 0.04f else 0.5f + 0.08f * sin(it * 0.9f) }
private val LOUD = FloatArray(BAND_COUNT) { 0.6f }
private val ZERO = FloatArray(BAND_COUNT)
private val WAVE = FloatArray(256) { 0.4f * sin(2f * PI.toFloat() * 9f * it / 256f) }
private val ZERO_WAVE = FloatArray(256)

private fun render(
    drawing: Glitch,
    width: Int,
    height: Int,
    frames: Int,
    palette: VizPalette = VizPalette.Artist,
    rate: Int = 60,
    keep: (Int) -> Boolean,
    beforeDraw: (io.github.yuroyami.kiteplayer.audioviz.viz.VizRenderState) -> Unit = {},
    afterFrame: (Int) -> Unit = {},
    source: (Int) -> SpectrumFrame,
): Map<Int, BufferedImage> {
    val kept = HashMap<Int, BufferedImage>()
    RenderHarness.forEachFrameOf(drawing, width, height, frames, palette, source, beforeDraw = beforeDraw, delta = 1f / rate) { bitmap, step ->
        afterFrame(step)
        if (keep(step)) kept[step] = bitmap.toBufferedImage()
    }
    return kept
}

private fun pixels(image: BufferedImage): IntArray = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)

private fun rows(image: BufferedImage, from: Int, to: Int): IntArray = image.getRGB(0, from, image.width, to - from, null, 0, image.width)

private fun differingRows(a: BufferedImage, b: BufferedImage): Int =
    (0 until a.height).count { y -> !rows(a, y, y + 1).contentEquals(rows(b, y, y + 1)) }

private fun luma(pixel: Int): Float =
    (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

private fun meanLuma(image: BufferedImage): Float = pixels(image).sumOf { luma(it).toDouble() }.toFloat() / (image.width * image.height)

private fun isYellow(pixel: Int): Boolean {
    val r = pixel shr 16 and 0xFF
    val g = pixel shr 8 and 0xFF
    val b = pixel and 0xFF
    return r > 170 && g > 170 && b < 110
}

private fun litShare(image: BufferedImage, from: Int, to: Int): Float {
    var lit = 0
    for (y in 0 until image.height) for (x in from until to) if (luma(image.getRGB(x, y)) > 0.2f) lit++
    return lit.toFloat() / ((to - from) * image.height)
}

/** The distinct gap widths of the torn rows, from the red edge to the cool line, in pixels. */
private fun tornStarts(clean: BufferedImage, torn: BufferedImage): Set<Int> {
    val widths = HashSet<Int>()
    for (y in 0 until torn.height) {
        if (rows(clean, y, y + 1).contentEquals(rows(torn, y, y + 1))) continue
        var red = -1
        var cool = -1
        for (x in 0 until torn.width) {
            val p = torn.getRGB(x, y)
            val r = p shr 16 and 0xFF
            val g = p shr 8 and 0xFF
            val b = p and 0xFF
            if (red < 0 && r > 150 && g < 120 && b < 100) red = x
            if (red >= 0 && x > red && b > r + 20 && g > r + 20) cool = x
        }
        if (red >= 0 && cool > red) widths += cool - red
    }
    return widths
}
