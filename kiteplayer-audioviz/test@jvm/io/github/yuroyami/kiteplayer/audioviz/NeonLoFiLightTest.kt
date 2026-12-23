package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.viz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.*
import java.io.File
import kotlin.math.*
import kotlin.test.*

class NeonLoFiLightTest {
    init { useSkiaGraphics() }
    @Test fun finishedPixelsUnderRapidMusicAndMaximumControls() {
        val report = File("build/neonlofi-qualification/finished-light.csv").apply { parentFile.mkdirs() }
        report.writeText("palette,max_controls,linear_luminance_flashes,red_swing_flashes,mean_linear_luminance,largest_luminance_swing_area\n")
        val samples = SyntheticSong.drumLoop(7f, beatsPerMinute = 240f)
        for (palette in listOf(VizPalette.Sunset, VizPalette.fromColors("Red fixture", listOf(Color.Red, Color(0.65f, 0.01f, 0.005f))))) {
            for (maxima in listOf(false, true)) {
                val viz = NeonLoFi()
                if (maxima) viz.params.forEach { it.value = it.max }
                viz.params[0].value = 3f
                val player = SongPlayer(samples, referencePower = 0.04)
                var current = player.latest
                val scene = ImageComposeScene(240, 424, Density(1f), content = {
                    VisualizerSurface(viz, { current }, palette = palette, modifier = Modifier.fillMaxSize(), post = true)
                })
                val light = FloatArray(240 * 424); val red = FloatArray(light.size); val pixels = IntArray(light.size)
                val general = FlashCaptureTest.AreaFlashes()
                // The red rule's own step on the red trace, as the survey counts it (#784, #972).
                val reds = FlashCaptureTest.redFlashes()
                var flashes = 0; var redFlashes = 0; var luma = 0.0
                val previous = FloatArray(light.size); var moved = 0f
                try {
                    repeat(180) { frame ->
                        current = player.next(1f / 60)
                        scene.render((frame + 1) * 16_666_667L).use { it.toComposeImageBitmap().readPixels(pixels) }
                        for (i in pixels.indices) {
                            // The one luminance every flash test reads (#782).
                            light[i] = FlashCaptureTest.luma(pixels[i])
                            // The red rule's own trace and counter, as every drawing's survey reads it (#784).
                            red[i] = FlashCaptureTest.redness(pixels[i])
                            luma += light[i] / light.size
                        }
                        if (frame > 0) {
                            var change = 0f
                            for (i in light.indices) change += abs(light[i] - previous[i])
                            moved = max(moved, change / light.size)
                        }
                        light.copyInto(previous)
                        general.add(light, 1f / 60); reds.add(red, 1f / 60)
                        flashes = max(flashes, general.recent); redFlashes = max(redFlashes, reds.recent)
                    }
                } finally { scene.close() }
                report.appendText("${palette.name},$maxima,$flashes,$redFlashes,${luma / 180},${general.widest}\n")
                // A black or frozen picture has no flashes either, so it has to show light and movement first.
                assertTrue(luma / 180 > 0.02, "Finished light $palette maxima=$maxima drew almost nothing: mean ${luma / 180}")
                // Movement is the mean change between frames: a calm road may light only small areas at a time.
                assertTrue(moved > 0.002f, "Finished light $palette maxima=$maxima never moved: change $moved")
                // The policy allows no saturated red flashing at all (#784): no finished colour is saturated red (#972).
                assertTrue(flashes <= 3, "Finished light $palette maxima=$maxima: luma=$flashes")
                assertEquals(0, redFlashes, "Finished light $palette maxima=$maxima: red=$redFlashes")
            }
        }
    }
    /** The ground's exposure for a display light, before the Brightness control and the guard. */
    private fun exposureOf(light: Float) =
        (light / NeonLoFiPaint.LIGHT_REFERENCE).pow(NeonLoFiPaint.GROUND_GAMMA).coerceAtMost(1.6f)

    @Test fun oneReferenceExposureIsMonotonicAndNeutralPalettesStayNeutral() {
        val paint = NeonLoFiPaint(); val world = NeonLoFiWorld()
        val neutral = VizPalette.fromColors("Neutral fixture", listOf(Color.DarkGray, Color.Gray, Color.LightGray))
        var previous = 0f
        var easedBefore = 0f
        var checked = 0
        for (i in 0..20) {
            val frame = neonFrame(i * 250_000L, i / 20f)
            val state = VizRenderState(frame, i / 4f, 0.25f, neutral)
            world.advance(state, world.controls, 0.37f); paint.prepare(state, world)
            val c = paint.color(NeonLoFiPaint.ASPHALT, 0.8f)
            // The silence floor fades as the music becomes audible, so light rises with the level from
            // there, once the eased light has come down from the floor to the level (#972).
            val floor = NeonLoFiPaint.IDLE_LIGHT * (1f - frame.audible.coerceIn(0f, 1f))
            val wanted = max(floor, lightFor(frame.level))
            if (frame.audible >= 1f && easedBefore <= wanted) { assertTrue(c.red >= previous, "light fell at step $i"); checked++ }
            if (i == 0) assertEquals(world.controls[3] * exposureOf(NeonLoFiPaint.IDLE_LIGHT), paint.exposure, 0.000001f)
            assertEquals(c.red, c.green, 0.015f); assertEquals(c.green, c.blue, 0.015f)
            previous = c.red
            // The exposure eases toward the level (#972): it moves toward it and never past it.
            val eased = paint.light
            if (i > 0) assertTrue(eased >= min(easedBefore, wanted) - 0.000001f && eased <= max(easedBefore, wanted) + 0.000001f,
                "light $eased left the way from $easedBefore to $wanted at step $i")
            easedBefore = eased
            // A redraw of the same step passes no time, so the guard's allowance scales that same light.
            // The allowance is a factor on the encoded colour, and the exposure is linear (#1456).
            val guarded = VizRenderState(frame, i / 4f, 0f, neutral).also { it.lightScale = 0.5f.pow(1f / 2.2f) }
            paint.prepare(guarded, world)
            assertEquals(eased, paint.light, 0f)
            assertEquals(world.controls[3] * exposureOf(eased) * 0.5f, paint.exposure, 0.000001f)
        }
        assertTrue(checked >= 10, "only $checked audible steps")
    }
}
