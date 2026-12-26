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

/** Honeycomb: 127 glass tiles that take their colour from their level, bent into four shapes. */
class HoneycombTest {

    init { useSkiaGraphics() }

    private fun run(honeycomb: Honeycomb, frames: Int, motion: Float = 1f, source: (Int) -> SpectrumFrame, each: (Int) -> Unit = {}) {
        RenderHarness.forEachFrameOf(honeycomb, 208, 117, frames, VizPalette.Artist, source = source,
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

    @Test
    fun theTilesFillSixRingsRoundTheMiddle() {
        val places = (0 until Honeycomb.TILES).map { Honeycomb.tileQ[it] to Honeycomb.tileR[it] }
        assertEquals(127, places.toSet().size, "every tile has a place of its own")
        assertEquals(0 to 0, places.first(), "the lowest frequency sits in the middle")
        fun ring(p: Pair<Int, Int>) = maxOf(abs(p.first), abs(p.second), abs(p.first + p.second))
        assertEquals(places.map(::ring), places.map(::ring).sorted(), "the rings climb the spectrum outward")
        assertEquals(6, places.maxOf(::ring))
    }

    @Test
    fun aTileRisesFastAndFallsSlowly() {
        val honeycomb = Honeycomb()
        play(honeycomb, RenderHarness.Song.Lively, rate = 60, seconds = 2f)
        assertTrue(honeycomb.level.max() > 80f, "the drums light the tiles, had ${honeycomb.level.max()}")
        val last = FloatArray(Honeycomb.TILES)
        var fall = 0f
        run(honeycomb, 240, source = { InjectedFrames.frame(VizDriver.LowHit, it) }) { step ->
            if (step > 0) for (i in last.indices) fall = maxOf(fall, last[i] - honeycomb.level[i])
            honeycomb.level.copyInto(last)
        }
        assertTrue(fall <= 2.1f, "a tile falls at most two levels of 255 in a frame, fell $fall")
    }

    /** Real tones, because the frames of [InjectedFrames] carry no power spectrum for the page's analyser. */
    @Test
    fun aLowToneLightsTheMiddleAndAHighToneTheRings() {
        fun levels(hertz: Float): FloatArray {
            val honeycomb = Honeycomb()
            val rate = 48_000
            val samples = FloatArray(rate * 8) { 0.4f * kotlin.math.sin(2.0 * kotlin.math.PI * hertz * it / rate).toFloat() }
            val player = SongPlayer(samples)
            run(honeycomb, 120, source = { player.next(1f / 60f) })
            return honeycomb.level.copyOf()
        }
        val low = levels(200f)
        val high = levels(8_000f)
        // The first seven tiles are the middle and its ring; the tone of 8 kHz sits near bin 43.
        val lowMiddle = low.take(7).average()
        val highMiddle = high.take(7).average()
        val lowRings = low.slice(37 until 61).average()
        val highRings = high.slice(37 until 61).average()
        println("honeycomb: the middle $lowMiddle low and $highMiddle high, the rings $lowRings low and $highRings high")
        assertTrue(lowMiddle > highMiddle + 40, "a low tone lights the middle, $lowMiddle against $highMiddle")
        assertTrue(highRings > lowRings + 20, "a high tone lights the rings, $highRings against $lowRings")
    }

    @Test
    fun aSectionBendsTheHiveWithoutAJump() {
        val honeycomb = Honeycomb()
        val previous = honeycomb.form.copyOf()
        var biggest = 0f
        run(honeycomb, InjectedFrames.STRUCTURE_STEP + 160, source = { InjectedFrames.frame(VizDriver.Section, it) }) {
            for (f in previous.indices) biggest = maxOf(biggest, abs(honeycomb.form[f] - previous[f]))
            assertEquals(1f, honeycomb.form.sum(), 1e-3f, "the shares of the shapes add up to one")
            honeycomb.form.copyInto(previous)
        }
        assertTrue(honeycomb.forms.form != "Disc", "a section leaves the flat disc, still ${honeycomb.forms.form}")
        assertTrue(honeycomb.form[Honeycomb.DISC] < 0.01f, "the disc is gone")
        assertTrue(biggest < 0.03f, "the bend eases, moved $biggest in one frame")
    }

    @Test
    fun aDropThrowsTheTilesApartAndTheyComeBack() {
        val honeycomb = Honeycomb()
        var most = 0f
        run(honeycomb, InjectedFrames.STRUCTURE_STEP + 180, source = { InjectedFrames.frame(VizDriver.Drop, it) }) { most = maxOf(most, honeycomb.burst) }
        assertTrue(most > 0.8f, "a drop throws the tiles apart, reached $most")
        assertEquals(0f, honeycomb.burst, "and they come back")
    }

    @Test
    fun reducedMotionHoldsTheBurst() {
        val honeycomb = Honeycomb()
        run(honeycomb, InjectedFrames.STRUCTURE_STEP + 60, motion = 0f, source = { InjectedFrames.frame(VizDriver.Drop, it) }) {
            assertEquals(0f, honeycomb.burst, "no tile flies under reduced motion")
        }
    }

    @Test
    fun aLouderTileIsLighterInEveryPalette() {
        for (palette in VizPalette.entries.filter { it != VizPalette.Artist }) {
            val quiet = FlashCaptureTest.luma(argb(Honeycomb.inkOf(palette, 0.05f)))
            val loud = FlashCaptureTest.luma(argb(Honeycomb.inkOf(palette, 0.95f)))
            assertTrue(loud > quiet + 0.1f, "${palette.name}: a loud tile at $loud over a quiet one at $quiet")
        }
    }

    private fun argb(colour: androidx.compose.ui.graphics.Color): Int =
        (0xFF shl 24) or ((colour.red * 255f + 0.5f).toInt() shl 16) or ((colour.green * 255f + 0.5f).toInt() shl 8) or (colour.blue * 255f + 0.5f).toInt()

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
}
