package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.OceanMist
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import io.github.yuroyami.kiteplayer.audioviz.viz.toOklab
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Ocean Mist on its own, outside the catalogue: each heard moment is a row that travels out to the
 * horizon, a low hit rises in front and arrives far out three seconds later, the moon stays fixed,
 * its reflection lies under it, and a drop cuts the reflection, which returns from the horizon.
 */
class OceanMistTest {

    init { useSkiaGraphics() }

    @Test
    fun drawsInkWithoutBlowingOut() {
        var ink = 0f
        var blown = 0f
        RenderHarness.forEachFrame(OceanMist(), 320, 200, 60, VizPalette.Classic, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 30) return@forEachFrame
            val pixels = pixelsOf(bitmap.width, bitmap.height) { bitmap.readPixels(it) }
            ink = maxOf(ink, inkFraction(pixels))
            blown = maxOf(blown, blownFraction(pixels))
        }
        println("ink ${percent(ink)}, blown ${percent(blown)}")
        assertTrue(ink > 0.004f, "the sea should put ink down, had ${percent(ink)}")
        assertTrue(blown <= 0.05f, "the picture should not saturate to white, had ${percent(blown)}")
    }

    @Test
    fun theFirstFrameShowsTheSeaDimlyLit() {
        val first = IntArray(WIDTH * HEIGHT)
        val loud = IntArray(WIDTH * HEIGHT)
        RenderHarness.forEachFrame(OceanMist(), WIDTH, HEIGHT, 150, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 0) bitmap.readPixels(first)
            if (step == 149) bitmap.readPixels(loud)
        }
        val sea = rows(first, 0.5f, 0.97f)
        assertTrue(lineFraction(sea) > 0.02f, "the first frame should already show lines on the sea, had ${percent(lineFraction(sea))}")
        val moon = rows(first, 0.1f, 0.45f).count { luma(it) > 0.6f }
        assertTrue(moon > 200, "the first frame should show the moon, had $moon bright pixels")
        // The lines of the first frame are the lines of loud music at a lower light.
        val dim = brightest(rows(first, 0.6f, 0.97f))
        val bright = brightest(rows(loud, 0.6f, 0.97f))
        val share = dim / bright
        println("first frame light ${percent(share)} of loud music")
        assertTrue(share in 0.25f..0.7f, "the first frame should be dimmer than loud music but readable, was ${percent(share)}")
    }

    @Test
    fun silenceMovesFarLessThanMusic() {
        val music = meanChange(RenderHarness.Song.Lively, SMALL_WIDTH, SMALL_HEIGHT, 300)
        val quiet = meanChange(RenderHarness.Song.Silence, SMALL_WIDTH, SMALL_HEIGHT, 300)
        println("change between frames: music $music, silence $quiet")
        assertTrue(music > 0.004f, "the music render should move, moved $music")
        assertTrue(quiet <= 0.2f * music, "silence should move at most a fifth as much as music: $quiet against $music")
    }

    @Test
    fun theDrumLoopMovesTheSeaTwiceAsMuchAsThePad() {
        // The mood law of the survey, at its own size and length (#1028).
        val calm = meanChange(RenderHarness.Song.Calm, 240, 150, 220)
        val lively = meanChange(RenderHarness.Song.Lively, 240, 150, 220)
        println("change between frames: pad $calm, drum loop $lively, x${lively / calm}")
        assertTrue(lively >= 2f * calm, "the drum loop should move the sea at least twice as much as the pad: $lively against $calm")
    }

    @Test
    fun aHeldToneKeepsTheFrontRowShape() {
        val steady = frontRowChange(tone(8f))
        val busy = frontRowChange(SyntheticSong.drumLoop(8f))
        println("front row change between frames: held tone $steady, drum loop $busy")
        assertTrue(steady < 0.25f * busy, "a held tone should hold the front row still: $steady against $busy")
        assertTrue(steady < 0.05f, "a held tone should give the same front row every frame, changed $steady")
    }

    @Test
    fun theLinesAreTealUnderTheMoonlitLook() {
        val pixels = IntArray(WIDTH * HEIGHT)
        RenderHarness.forEachFrame(OceanMist(), WIDTH, HEIGHT, 120, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 119) bitmap.readPixels(pixels)
        }
        val near = meanHue(rows(pixels, 0.62f, 0.97f))
        val teal = Color(0xFF43B7C2).toOklab().hue
        println("line hue near $near, teal $teal")
        assertTrue(abs(near - teal) < 25f, "the near lines should be teal, hue $near against $teal")
        // The bottom stays mostly dark water: the lines are fine, not a fill.
        val lit = rows(pixels, 0.75f, 1f).count { luma(it) > 0.25f }.toFloat() / (WIDTH * HEIGHT / 4)
        assertTrue(lit < 0.35f, "the front of the sea should not fill with cyan, ${percent(lit)} lit")
    }

    @Test
    fun aWideStereoMixWidensTheReflection() {
        val mono = silverSpread(null)
        val wide = silverSpread(SyntheticSong.drumLoopSide(8f))
        println("reflection spread: mono $mono, stereo $wide")
        assertTrue(wide > 1.1f * mono, "a wide stereo mix should widen the reflection: $wide against $mono")
    }

    @Test
    fun aRowBehindTheFrontRowIsTheFrontRowThatLongAgo() {
        val sea = OceanMist()
        var front = FloatArray(0)
        var second = Float.MAX_VALUE
        var third = Float.MAX_VALUE
        // Thirty rows are one heard second back and ninety rows three seconds back, at sixty frames a second.
        RenderHarness.forEachFrame(sea, 160, 90, 250, VizPalette.Prism, RenderHarness.Song.Lively) { _, step ->
            when (step) {
                60 -> front = sea.rowSamples(0)
                120 -> second = (29..31).minOf { farthest(sea.rowSamples(it), front) }
                240 -> third = (89..91).minOf { farthest(sea.rowSamples(it), front) }
            }
        }
        println("a second later the row is off by $second, three seconds later by $third")
        assertTrue(second < 0.01f, "row 30 a second later should be the front row, was off by $second")
        assertTrue(third < 0.01f, "row 90 three seconds later should be the front row, was off by $third")
    }

    @Test
    fun theSeaHasNinetySixRowsAtAThirtiethOfASecond() {
        assertTrue(OceanMist.ROWS == 96 && OceanMist.ROWS_PER_SECOND == 30f, "the sea should keep 96 rows, 30 a second")
        val sea = OceanMist()
        RenderHarness.forEachFrame(sea, 160, 90, 240, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ -> }
        // A smaller picture thins the far lines, so count them where every row has room.
        val visible = sea.visibleRows(1920f, 1080f)
        println("$visible rows show on a 1920 by 1080 picture")
        assertTrue(visible >= 60, "most rows should show, $visible did")
    }

    /** The waves of a tall view once grew with its height, and an empty band lay under the horizon (#1900). */
    @Test
    fun aTallViewHasLinesDirectlyUnderTheHorizon() {
        val wide = 360
        val tall = 780
        val pixels = IntArray(wide * tall)
        RenderHarness.forEachFrame(OceanMist(), wide, tall, 200, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 199) bitmap.readPixels(pixels)
        }
        // Right of the moonlight, so only the lines of the sea count.
        val from = wide * 7 / 10
        var steps = 0
        for (y in (0.37f * tall).toInt() until (0.45f * tall).toInt()) for (x in from until wide) {
            if (abs(luma(pixels[y * wide + x]) - luma(pixels[(y + 1) * wide + x])) > 0.02f) steps++
        }
        val share = steps.toFloat() / ((wide - from) * (0.08f * tall))
        println("line edges under the horizon of a tall view: ${percent(share)}")
        assertTrue(share > 0.1f, "the sea should reach the horizon, ${percent(share)} of the band has line edges")
    }

    @Test
    fun aLowHitIsRowThirtyASecondLaterAndRowNinetyThreeSecondsLater() {
        val sea = OceanMist()
        val first = InjectedFrames.HIT_STEPS.first()
        var atOne = 0f
        var besideOne = 1f
        var atThree = 0f
        var besideThree = 1f
        RenderHarness.forEachFrameOf(sea, 160, 90, first + 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step) }) { _, step ->
            if (step == first + 60) {
                atOne = sea.liftAt(1.0)
                besideOne = sea.liftAt(0.75)
            }
            if (step == first + 180) {
                atThree = sea.liftAt(3.0)
                besideThree = sea.liftAt(2.75)
            }
        }
        println("lift one second back $atOne (a quarter second nearer $besideOne), three seconds back $atThree ($besideThree)")
        assertTrue(atOne > 0.5f, "row 30 should hold the hit a second later, had $atOne")
        assertTrue(besideOne < 0.2f, "the rows beside it should not, had $besideOne")
        assertTrue(atThree > 0.5f, "row 90 should hold the hit three seconds later, had $atThree")
        assertTrue(besideThree < 0.2f, "the rows beside it should not, had $besideThree")
    }

    @Test
    fun aPauseHoldsTheSeaAndTheRowsAgeOnlyOnHeardTime() {
        val sea = OceanMist()
        val first = InjectedFrames.HIT_STEPS.first()
        val pauseFrom = first + 24
        val pauseSteps = 120
        var held: SpectrumFrame? = null
        val source = { step: Int ->
            when {
                step < pauseFrom -> InjectedFrames.frame(VizDriver.LowHit, step).also { held = it }
                step < pauseFrom + pauseSteps -> held!!.withPulseHeld().withEvents(held = true)
                else -> InjectedFrames.frame(VizDriver.LowHit, step - pauseSteps)
            }
        }
        var changed = -1f
        var before: IntArray? = null
        var atOne = 0f
        var duringPause = 0f
        RenderHarness.forEachFrameOf(sea, 160, 90, pauseFrom + pauseSteps + 60, VizPalette.Prism, source = source) { bitmap, step ->
            if (step == pauseFrom + 5) before = pixelsOf(160, 90) { bitmap.readPixels(it) }
            if (step == pauseFrom + pauseSteps - 1) {
                changed = difference(before!!, pixelsOf(160, 90) { bitmap.readPixels(it) })
                duringPause = (0..6).maxOf { sea.liftAt(0.37 + it * 0.01) }
            }
            // The hit landed 24 heard steps before the pause, so it is a heard second back 36 steps after it.
            if (step == pauseFrom + pauseSteps + 36) atOne = sea.liftAt(1.0)
        }
        println("change over the pause $changed, lift 0.4 s back in the pause $duringPause, a heard second after the hit $atOne")
        assertEquals(0f, changed, "the sea should hold still under a pause")
        assertTrue(duringPause > 0.5f, "under the pause the hit should stay 0.4 heard seconds back, had $duringPause")
        assertTrue(atOne > 0.5f, "the hit should be row 30 a heard second later, pause aside, had $atOne")
    }

    @Test
    fun theMoonKeepsItsPlaceAndSize() {
        val moons = ArrayList<Pair<Float, Int>>()
        RenderHarness.forEachFrameOf(OceanMist(), WIDTH, HEIGHT, 160, VizPalette.Artist,
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
            if (step % 20 == 19) moons += moonOf(pixelsOf(WIDTH, HEIGHT) { bitmap.readPixels(it) })
        }
        RenderHarness.forEachFrame(OceanMist(), WIDTH, HEIGHT, 300, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step % 40 == 39) moons += moonOf(pixelsOf(WIDTH, HEIGHT) { bitmap.readPixels(it) })
        }
        val xs = moons.map { it.first }
        val areas = moons.map { it.second }
        println("moon centre ${xs.min()} to ${xs.max()}, area ${areas.min()} to ${areas.max()}")
        assertTrue(xs.max() - xs.min() < 0.5f, "the moon should not move, its centre moved ${xs.max() - xs.min()} px")
        assertTrue(areas.max() - areas.min() <= areas.max() / 50, "the moon should not change size, area ${areas.min()} to ${areas.max()}")
    }

    @Test
    fun theLitPathLiesUnderTheMoon() {
        val sea = OceanMist()
        var centre = 0f
        var shown = 0f
        RenderHarness.forEachFrame(sea, WIDTH, HEIGHT, 200, VizPalette.Artist, RenderHarness.Song.Lively) { _, step ->
            if (step == 199) {
                centre = sea.reflectionCentre
                shown = sea.reflectionShown
            }
        }
        val moon = OceanMist.moonShareX(OceanMist.landscapeShare(WIDTH.toFloat() / HEIGHT))
        println("reflection centre $centre, moon $moon, shown ${percent(shown)}")
        assertTrue(abs(centre - moon) < 0.05f, "the reflection should lie under the moon: $centre against $moon")
        assertTrue(shown > 0.2f, "the reflection should show, ${percent(shown)} did")
    }

    @Test
    fun aDropCutsTheReflectionAndItReturnsFromTheHorizon() {
        val sea = OceanMist()
        val landed = InjectedFrames.STRUCTURE_STEP
        var before = 0f
        var cut = 1f
        var back = 0f
        var farBack = -1
        var nearBack = -1
        RenderHarness.forEachFrameOf(sea, WIDTH, HEIGHT, landed + 200, VizPalette.Artist,
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { _, step ->
            if (step == landed - 1) before = sea.reflectionShown
            if (step == landed + 15) cut = sea.reflectionShown
            if (step == landed + 190) back = sea.reflectionShown
            if (step > landed && farBack < 0 && sea.reflectionMask(0.1f) > 0.5f) farBack = step - landed
            if (step > landed && nearBack < 0 && sea.reflectionMask(0.9f) > 0.5f) nearBack = step - landed
        }
        println(
            "reflection shown ${percent(before)} before the drop, ${percent(cut)} after it " +
                "(hidden ${percent(1f - cut / before)}), ${percent(back)} later; far back at $farBack steps, near at $nearBack",
        )
        assertTrue(cut < 0.3f * before, "a drop should cut the moonlight: ${percent(cut)} against ${percent(before)}")
        assertTrue(farBack in 1 until nearBack, "the reflection should return far first: far $farBack, near $nearBack")
        assertTrue(nearBack <= 150, "the reflection should be back within two and a half seconds, near returned at $nearBack")
        assertTrue(back > 0.6f * before, "the reflection should come back: ${percent(back)} against ${percent(before)}")
    }

    @Test
    fun theFormsFollowTheMusic() {
        val sea = OceanMist()
        var before = ""
        var chop = 0f
        var turned = 0f
        var after = ""
        RenderHarness.forEachFrameOf(sea, 64, 36, 120, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(null, step) }) { _, step ->
            if (step == 30) {
                before = sea.formName
                chop = sea.chopValue
                sea.morph()
                turned = sea.chopValue
                sea.birth()
            }
            if (step == 119) after = sea.formName
        }
        assertEquals("Clear", before)
        assertEquals(-chop, turned, "a morph turns the chop")
        assertEquals("Crossed", after, "a birth brings a second swell train")
        val hazy = OceanMist()
        RenderHarness.forEachFrameOf(hazy, 64, 36, InjectedFrames.STRUCTURE_STEP + 240, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.Breakdown, step) }) { _, _ -> }
        println("forms: ${sea.formName}, after a breakdown ${hazy.formName} (haze ${hazy.hazeValue})")
        assertEquals("Hazy", hazy.formName, "a breakdown brings the haze")
    }

    @Test
    fun noColourCarriesSaturatedRed() {
        for (palette in VizPalette.entries + VizPalette.Artist) {
            var worst = 0f
            RenderHarness.forEachFrame(OceanMist(), 160, 90, 30, palette, RenderHarness.Song.Lively) { bitmap, step ->
                if (step != 29) return@forEachFrame
                for (pixel in pixelsOf(160, 90) { bitmap.readPixels(it) }) {
                    if (luma(pixel) < 0.1f) continue
                    worst = maxOf(worst, redShare(Color(pixel)))
                }
            }
            assertTrue(worst <= 0.8f, "${palette.name}: red share $worst")
        }
        assertTrue(redShare(Color(OceanMist.safe(0.6f, 0.25f, 25f))) <= OceanMist.SEA_RED_SHARE)
    }

    // Helpers.

    private fun farthest(a: FloatArray, b: FloatArray): Float = a.indices.maxOf { abs(a[it] - b[it]) }

    /** The centre x in pixels and the pixel count of the bright disc in the sky. */
    private fun moonOf(pixels: IntArray): Pair<Float, Int> {
        var sum = 0f
        var count = 0
        val bottom = (0.45f * HEIGHT).toInt()
        for (index in 0 until bottom * WIDTH) {
            if (luma(pixels[index]) < 0.5f) continue
            sum += index % WIDTH
            count++
        }
        return (if (count > 0) sum / count else -1f) to count
    }

    private fun meanChange(song: RenderHarness.Song, width: Int, height: Int, frames: Int): Float {
        var previous: IntArray? = null
        var sum = 0f
        var count = 0
        RenderHarness.forEachFrame(OceanMist(), width, height, frames, VizPalette.Prism, song) { bitmap, step ->
            if (step < frames - 100) return@forEachFrame
            val pixels = IntArray(width * height)
            bitmap.readPixels(pixels)
            previous?.let { sum += difference(it, pixels); count++ }
            previous = pixels
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun frontRowChange(samples: FloatArray): Float {
        val drawing = OceanMist()
        val player = SongPlayer(samples)
        var previous: FloatArray? = null
        var most = 0f
        RenderHarness.forEachFrameOf(drawing, SMALL_WIDTH, SMALL_HEIGHT, 240, VizPalette.Prism, source = { player.next(1f / 60f) }) { _, step ->
            if (step < 120) return@forEachFrameOf
            val row = drawing.frontRow.copyOf()
            previous?.let { before ->
                var change = 0f
                for (index in row.indices) change = maxOf(change, abs(row[index] - before[index]))
                most = maxOf(most, change)
            }
            previous = row
        }
        return most
    }

    /** How far the silver slivers spread either side of their middle, across the width. */
    private fun silverSpread(side: FloatArray?): Float {
        val player = SongPlayer(SyntheticSong.drumLoop(8f), side = side)
        val xs = ArrayList<Float>()
        var widest = 0f
        val source = { _: Int -> player.next(1f / 60f).also { widest = maxOf(widest, it.width) } }
        RenderHarness.forEachFrameOf(OceanMist(), WIDTH, HEIGHT, 240, VizPalette.Artist, source = source) { bitmap, step ->
            if (step < 150 || step % 10 != 0) return@forEachFrameOf
            val pixels = IntArray(WIDTH * HEIGHT)
            bitmap.readPixels(pixels)
            for (index in pixels.indices) {
                val y = (index / WIDTH).toFloat() / HEIGHT
                if (y < 0.55f) continue
                if (isSilver(pixels[index])) xs += (index % WIDTH).toFloat() / WIDTH
            }
        }
        println("stereo width reached $widest, ${xs.size} silver pixels")
        if (xs.size < 2) return 0f
        val mean = xs.sum() / xs.size
        return sqrt(xs.sumOf { ((it - mean) * (it - mean)).toDouble() }.toFloat() / xs.size)
    }

    private fun tone(seconds: Float): FloatArray {
        val rate = 48_000
        return FloatArray((seconds * rate).toInt()) { index ->
            val time = index.toFloat() / rate
            0.3f * sin(2f * PI.toFloat() * 330f * time)
        }
    }

    /** A moonlit sliver: light, with red close to blue, unlike the teal lines. */
    private fun isSilver(pixel: Int): Boolean {
        val (r, g, b) = channels(pixel)
        return r > 70 && g > 70 && b > 70 && abs(r - b) < 45 && r > g - 40
    }

    private fun meanHue(pixels: IntArray): Float {
        var x = 0.0
        var y = 0.0
        for (pixel in pixels) {
            val (r, g, b) = channels(pixel)
            if (maxOf(r, g, b) < 50) continue
            val lab = Color(r / 255f, g / 255f, b / 255f).toOklab()
            if (lab.chroma < 0.04f) continue
            x += cos(lab.hue * PI / 180.0)
            y += sin(lab.hue * PI / 180.0)
        }
        val degrees = (atan2(y, x) * 180.0 / PI).toFloat()
        return if (degrees < 0f) degrees + 360f else degrees
    }

    private fun brightest(pixels: IntArray): Float {
        val sorted = pixels.map { luma(it) }.sorted()
        if (sorted.isEmpty()) return 0f
        return sorted[(sorted.size * 0.98f).toInt().coerceAtMost(sorted.size - 1)]
    }

    private fun rows(pixels: IntArray, from: Float, to: Float): IntArray {
        val top = (from * HEIGHT).toInt()
        val bottom = (to * HEIGHT).toInt().coerceAtMost(HEIGHT)
        return pixels.copyOfRange(top * WIDTH, bottom * WIDTH)
    }

    private inline fun pixelsOf(width: Int, height: Int, read: (IntArray) -> Unit): IntArray =
        IntArray(width * height).also(read)

    private fun inkFraction(pixels: IntArray): Float = pixels.count { luma(it) > 0.07f }.toFloat() / pixels.size

    private fun lineFraction(pixels: IntArray): Float = pixels.count { luma(it) > 0.12f }.toFloat() / pixels.size

    private fun blownFraction(pixels: IntArray): Float = pixels.count { pixel -> channels(pixel).all { it > 245 } }.toFloat() / pixels.size

    private fun difference(a: IntArray, b: IntArray): Float {
        var sum = 0f
        for (index in a.indices) sum += abs(luma(a[index]) - luma(b[index]))
        return sum / a.size
    }

    private fun channels(pixel: Int): IntArray = intArrayOf(pixel shr 16 and 0xFF, pixel shr 8 and 0xFF, pixel and 0xFF)

    private fun luma(pixel: Int): Float =
        0.2126f * (pixel shr 16 and 0xFF) / 255f + 0.7152f * (pixel shr 8 and 0xFF) / 255f + 0.0722f * (pixel and 0xFF) / 255f

    private fun percent(value: Float): String = "${(value * 1000).toInt() / 10f}%"

    private companion object {
        const val WIDTH = 480
        const val HEIGHT = 270
        const val SMALL_WIDTH = 240
        const val SMALL_HEIGHT = 135
    }

    /** A change of form turns the rows written after it and leaves the sea already drawn where it is (#1468). */
    @Test
    fun aChangeOfFormDoesNotMirrorTheWholeSea() {
        val sea = OceanMist()
        val width = 160
        val height = 100
        var before = FloatArray(0)
        var after = FloatArray(0)
        RenderHarness.forEachFrameOf(sea, width, height, 241, VizPalette.Prism, source = { InjectedFrames.frame(null, it) },
            beforeDraw = { state -> if (state.instant > 240.5 / 60 && before.isNotEmpty() && after.isEmpty()) sea.morph() }) { bitmap, step ->
            if (step == 239 || step == 240) {
                val pixels = IntArray(width * height)
                bitmap.readPixels(pixels)
                val light = FloatArray(pixels.size) { luma(pixels[it]) }
                if (step == 239) before = light else after = light
            }
        }
        var kept = 0f
        var mirrored = 0f
        for (y in height * 7 / 10 until height) for (x in 0 until width) {
            kept += abs(after[y * width + x] - before[y * width + x])
            mirrored += abs(after[y * width + x] - before[y * width + width - 1 - x])
        }
        assertTrue(kept < mirrored, "the sea moved by $kept from the picture before and by $mirrored from its mirror image")
    }
}
