package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Glitch
import kotlin.test.Test
import kotlin.test.assertTrue

/** Glitch against the real analyser and its event delivery. */
class GlitchMusicTest {
    init { useSkiaGraphics() }

    @Test
    fun theDrumsTearTheFieldsBrieflyAndTheSignalIsCleanBetweenHits() {
        val seconds = 10f
        val player = SongPlayer(SyntheticSong.drumLoop(seconds + 4f))
        val drawing = Glitch()
        var torn = 0
        val frames = (seconds * 60).toInt()
        RenderHarness.forEachFrameOf(drawing, 160, 100, frames, VizPalette.Artist, { player.next(1f / 60f) }, { player.future }) { _, _ ->
            if (drawing.scene.tearShift > 0f) torn++
        }
        println("glitch over $frames frames of drums: ${drawing.scene.tears} tears, $torn torn frames")
        assertTrue(drawing.scene.tears >= 3, "the drums tear the fields: ${drawing.scene.tears} tears")
        // A tear lasts 0.09 s and the lockout is 0.22 s, so the signal is clean far more often than torn.
        assertTrue(torn <= frames / 4, "the fields are torn in $torn of $frames frames")
    }

    @Test
    fun acousticMaterialHasLongCleanStretches() {
        val seconds = 12f
        val drawing = Glitch()
        var longest = 0
        var run = 0
        val frames = (seconds * 60).toInt()
        RenderHarness.forEachFrame(drawing, 160, 100, frames, VizPalette.Artist, RenderHarness.Song.Calm) { _, _ ->
            if (drawing.scene.tearShift > 0f || drawing.scene.rollAge >= 0f) run = 0 else run++
            longest = maxOf(longest, run)
        }
        println("glitch on the calm pad: ${drawing.scene.tears} tears, longest clean stretch $longest frames")
        assertTrue(longest >= 4 * 60, "the calm pad has no clean stretch of four seconds: $longest frames")
    }
}
