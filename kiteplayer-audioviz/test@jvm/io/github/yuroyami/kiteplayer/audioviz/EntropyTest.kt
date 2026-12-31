package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.Entropy
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Entropy: a figure of lace that music takes apart and that a morph or a drop puts back in order. */
class EntropyTest {

    init { useSkiaGraphics() }

    private fun disorderAfter(song: RenderHarness.Song, frames: Int, motion: Float = 1f, control: Float = 1f): Float {
        val entropy = Entropy()
        entropy.params.single().value = control
        RenderHarness.forEachFrame(entropy, 64, 36, frames, VizPalette.Artist, song, beforeDraw = { it.motionScale = motion }) { _, _ -> }
        return entropy.disorder
    }

    @Test
    fun theShaderCompiles() {
        val entropy = Entropy()
        RenderHarness.forEachFrame(entropy, 64, 36, 2, VizPalette.Artist, RenderHarness.Song.Lively) { _, _ -> }
        assertEquals(null, entropy.compileError)
    }

    @Test
    fun musicMakesDisorderAndSilenceMakesNone() {
        val music = disorderAfter(RenderHarness.Song.Lively, 180)
        val silence = disorderAfter(RenderHarness.Song.Silence, 180)
        println("entropy: disorder $music after three seconds of drums, $silence after three of silence")
        assertTrue(music > 0.08f, "music takes the figure apart, reached $music")
        assertEquals(0f, silence, "silence leaves it in order")
    }

    @Test
    fun loudMusicMakesDisorderFasterThanACalmPad() {
        val loud = disorderAfter(RenderHarness.Song.Lively, 300)
        val calm = disorderAfter(RenderHarness.Song.Calm, 300)
        println("entropy: disorder $loud under drums, $calm under a calm pad")
        assertTrue(calm < loud * 0.8f, "a calm pad makes $calm, the drum loop $loud")
    }

    @Test
    fun theDecayControlSetsThePace() {
        val slow = disorderAfter(RenderHarness.Song.Lively, 120, control = 0.4f)
        val fast = disorderAfter(RenderHarness.Song.Lively, 120, control = 2f)
        assertTrue(fast > slow * 3f, "Decay speeds it up: $slow against $fast")
    }

    @Test
    fun aDropBringsANewFigureInOrderWithoutAJump() {
        val entropy = Entropy()
        var before = 0f
        var last = 0f
        var biggest = 0f
        var lowest = 1f
        val start = entropy.walk
        RenderHarness.forEachFrameOf(entropy, 64, 36, InjectedFrames.STRUCTURE_STEP + 200, VizPalette.Artist,
            source = { InjectedFrames.frame(VizDriver.Drop, it) }) { _, step ->
            if (step == InjectedFrames.STRUCTURE_STEP - 1) before = entropy.disorder
            if (step >= InjectedFrames.STRUCTURE_STEP) lowest = minOf(lowest, entropy.disorder)
            if (step > 0) biggest = maxOf(biggest, abs(entropy.disorder - last))
            last = entropy.disorder
        }
        println("entropy: disorder $before before the drop, down to $lowest, at most $biggest a frame, walked ${entropy.walk - start}")
        assertTrue(before > 0f, "the music had made some disorder")
        assertEquals(0f, lowest, "the drop puts the figure back in order")
        assertTrue(biggest < 0.02f, "the order comes back in steps too small to see, $biggest")
        assertTrue(abs(entropy.walk - start) > 0.5f, "and the figure is another one")
    }

    @Test
    fun aRestartDrawsTheSamePictureAgain() {
        val entropy = Entropy()
        fun pixels(): IntArray {
            val out = IntArray(96 * 54)
            RenderHarness.forEachFrame(entropy, 96, 54, 120, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
                if (step == 119) bitmap.readPixels(out)
            }
            return out
        }
        assertContentEquals(pixels(), pixels())
    }

    @Test
    fun noPixelIsSaturatedRedInAnyPalette() {
        for (palette in VizPalette.entries) {
            var red = 0
            RenderHarness.forEachFrame(Entropy(), 96, 54, 60, palette, RenderHarness.Song.Lively) { bitmap, step ->
                if (step % 20 != 19) return@forEachFrame
                red += IntArray(96 * 54).also { bitmap.readPixels(it) }.count { FlashCaptureTest.redness(it) > 0f }
            }
            assertEquals(0, red, "${palette.name} puts down saturated red")
        }
    }
}
