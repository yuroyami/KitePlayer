package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.*
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.*
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.*
import kotlin.test.*

internal fun neonState(index: Int, fps: Int = 60, held: Boolean = false, level: Float = 0.7f,
    motion: Float = 1f, palette: VizPalette = VizPalette.Vapor): VizRenderState {
    val time = index.toFloat() / fps
    val bands = FloatArray(64) { b ->
        level * (0.06f + 0.85f * max(0f, sin(b * 0.31f - time * (1f + b % 4))) *
            (0.4f + 0.6f * max(0f, cos(time * 0.41f + b * 0.08f))))
    }
    val sound = SpectrumFrame(index * 1_000_000L / fps, bands, bands, FloatArray(0), level, level * 0.7f,
        level * 0.6f, level * 0.5f, 0f, 0f, loudLong = level,
        mood = 0.5f, density = 0.6f, centroid = 0.4f, held = held)
    return VizRenderState(sound, time, 1f / fps, palette).also { it.motionScale = motion }
}

class NeonLoFiRenderTest {
    init { useSkiaGraphics() }
    private val directory = File("build/neonlofi-preview").apply { mkdirs() }
    @Test fun musicalRoadAtPhoneAndWideSizesWithBothBackgrounds() {
        for (scene in 1..4) {
            val viz = NeonLoFi()
            assertTrue(viz.runs, viz.compileError)
            viz.params[0].value = scene.toFloat()
            viz.params[6].value = 0f
            val settings = viz.params.map { it.value }.toFloatArray()
            for (i in 0..1800) viz.world.advance(neonState(i, fps = 20), settings, 0.37f)
            for (portable in listOf(false, true)) for ((w, h) in listOf(960 to 540, 432 to 960)) {
                viz.forcePortable = portable
                val image = ImageBitmap(w, h)
                val state = neonState(1801, fps = 20, held = true)
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(w.toFloat(), h.toFloat())) {
                    with(viz) { draw(state); drawFront(state) }
                }
                ImageIO.write(with(RenderHarness) { image.toBufferedImage() }, "png",
                    File(directory, "scene-$scene-${w}x$h-${if (portable) "canvas" else "shader"}.png"))
                if (!portable) {
                    val fixtureFolder = File(directory, if (w == 960) "gpu-wide" else "gpu-phone").apply { mkdirs() }
                    NeonLoFiGpuFixture.write(viz, state, fixtureFolder, scene)
                    ImageIO.write(with(RenderHarness) { image.toBufferedImage() }, "png", File(fixtureFolder, "neon-$scene-reference.png"))
                }
                val top = listOf(viz.floor.mesh, viz.decor.far, viz.decor.wires, viz.decor.near, viz.decor.glow)
                val triangles = top.sumOf { it.indexCount / 3 }
                val background = if (portable) (viz.fallback.ground.indexCount + viz.fallback.light.indexCount) / 3 else 0
                println("Neon scene=$scene $w x $h portable=$portable triangles=$triangles background=$background")
                assertTrue(triangles <= if (portable) 1500 else 6000, "Triangle budget $triangles")
                assertTrue(background <= 1500, "Canvas background budget $background")
            }
        }
    }

    @Test fun theSunAndTheHorizonStayStillThroughHitsAndStructure() {
        for (driver in listOf(VizDriver.LowHit, VizDriver.BodyHit, VizDriver.Drop, VizDriver.Section)) {
            val viz = NeonLoFi()
            var sun: List<Float>? = null
            var horizon = Float.NaN
            RenderHarness.forEachFrameOf(viz, 320, 180, 160, VizPalette.Prism,
                source = { InjectedFrames.frame(driver, it) }) { _, step ->
                if (step < 2) return@forEachFrameOf
                val now = viz.view.sun.toList()
                if (sun == null) { sun = now; horizon = viz.view.horizon }
                assertEquals(sun, now, "the sun moved on $driver at step $step")
                assertEquals(horizon, viz.view.horizon, "the horizon moved on $driver at step $step")
            }
        }
    }

    @Test fun theWiresSagBetweenPolesOnTheHillSideAndTheLampsStandOnTheSeaSide() {
        val viz = NeonLoFi()
        RenderHarness.forEachFrameOf(viz, 640, 360, 120, VizPalette.Prism,
            source = { InjectedFrames.frame(null, it) }) { _, _ -> }
        assertTrue(viz.decor.spanCount >= 3, "only ${viz.decor.spanCount} wire spans")
        assertTrue(viz.decor.lampCount >= 2, "only ${viz.decor.lampCount} lamps")
        // Every wire point lies left of the road's centre line wherever that line reaches on screen.
        val positions = viz.decor.wires.positionsExact()
        val centre = FloatArray(2)
        var road = Float.NEGATIVE_INFINITY
        for (d in 1..(NeonLoFiDecor.POLE_FAR.toInt() + 40)) {
            viz.world.flight.projectLocal(0f, 0f, d.toFloat(), 640f, 360f, centre); road = max(road, centre[0])
        }
        var most = Float.NEGATIVE_INFINITY
        for (i in positions.indices step 2) most = max(most, positions[i])
        assertTrue(most < road, "a wire reaches $most, past the road at $road")
    }

    @Test fun theArtistLookHoldsItsColoursAndOtherPalettesKeepItsValues() {
        val world = NeonLoFiWorld()
        fun roles(palette: VizPalette) =
            NeonLoFiPaint().also { it.prepare(neonState(0, palette = palette), world) }.roles.copyOf()
        fun lum(r: FloatArray, role: Int) = 0.2126f * r[role * 3] + 0.7152f * r[role * 3 + 1] + 0.0722f * r[role * 3 + 2]
        val artist = roles(NeonLoFiPaint.LOOK.palette)
        for (palette in listOf(NeonLoFiPaint.LOOK.palette, VizPalette.Prism, VizPalette.Vapor, VizPalette.Fire, VizPalette.Mono)) {
            val r = roles(palette)
            // The value structure: dark land under a darker sky top, a brighter horizon and a bright sun.
            assertTrue(lum(r, NeonLoFiPaint.LAND) < lum(r, NeonLoFiPaint.ASPHALT), "${palette.name}: land against asphalt")
            assertTrue(lum(r, NeonLoFiPaint.SKY_TOP) < lum(r, NeonLoFiPaint.SKY_LOW), "${palette.name}: sky top against horizon")
            assertTrue(lum(r, NeonLoFiPaint.SKY_LOW) * 3f < lum(r, NeonLoFiPaint.SUN_LOW), "${palette.name}: horizon against sun")
            for (role in 0 until NeonLoFiPaint.ROLES) {
                val sum = r[role * 3] + r[role * 3 + 1] + r[role * 3 + 2]
                assertTrue(sum <= 0f || r[role * 3] / sum < 0.8f, "${palette.name}: role $role is saturated red")
            }
        }
        val mono = roles(VizPalette.fromColors("Neutral fixture", listOf(Color.DarkGray, Color.Gray, Color.LightGray)))
        val apricot = NeonLoFiPaint.APRICOT
        assertTrue(artist[NeonLoFiPaint.SUN_LOW * 3] > artist[NeonLoFiPaint.SUN_LOW * 3 + 2] * 3f, "the Artist sun is warm")
        assertTrue(apricot.red > apricot.blue)
        for (role in 0 until NeonLoFiPaint.ROLES)
            assertEquals(mono[role * 3], mono[role * 3 + 2], 0.002f + mono[role * 3] * 0.02f, "neutral role $role stays grey")
    }

    @Test fun theDashesStandAtWholeMultiplesOfTheDashAndTheWetRoadIsBrighter() {
        fun run(driver: VizDriver?, keep: Int): Pair<NeonLoFi, java.awt.image.BufferedImage?> {
            val viz = NeonLoFi()
            var kept: java.awt.image.BufferedImage? = null
            RenderHarness.forEachFrameOf(viz, 320, 180, keep + 1, VizPalette.Prism,
                source = { InjectedFrames.frame(driver, it) }) { bitmap, step ->
                if (step == keep) kept = with(RenderHarness) { bitmap.toBufferedImage() }
            }
            return viz to kept
        }
        val floor = run(null, 100).first.floor
        assertTrue(floor.dashCount >= 6, "only ${floor.dashCount} dashes")
        for (i in 0 until floor.dashCount) {
            val start = floor.dashStarts[i]
            assertEquals(0.0, abs(start - (start / NeonLoFiFlight.DASH).roundToLong() * NeonLoFiFlight.DASH), 1e-9,
                "dash $i starts at $start")
        }
        fun roadLuma(image: java.awt.image.BufferedImage): Float {
            var sum = 0.0; var count = 0
            for (y in (image.height * 0.66f).toInt() until (image.height * 0.95f).toInt())
                for (x in (image.width * 0.3f).toInt() until (image.width * 0.7f).toInt()) {
                    val p = image.getRGB(x, y)
                    sum += 0.2126 * (p shr 16 and 255) / 255 + 0.7152 * (p shr 8 and 255) / 255 + 0.0722 * (p and 255) / 255
                    count++
                }
            return (sum / count).toFloat()
        }
        val wet = roadLuma(run(VizDriver.Breakdown, 156).second!!)
        val dry = roadLuma(run(null, 156).second!!)
        println("neon road: wet $wet, dry $dry")
        assertTrue(wet > dry + 0.005f, "the wet road is not brighter: $wet against $dry")
    }

    @Test fun theWideRoadIsDarkAsphaltWithItsLightInNarrowStreaks() {
        // The lowest fifth of a landscape view under the drum loop: mostly dark, lit only by the reflections.
        for (steps in listOf(150, 300)) {
            val image = RenderHarness.render(NeonLoFi(), 416, 234, steps, VizPalette.Artist, RenderHarness.Song.Lively)
            val lumas = ArrayList<Float>()
            for (y in (image.height * 0.8f).toInt() until image.height) for (x in 0 until image.width) {
                val p = image.getRGB(x, y)
                lumas += (0.2126f * (p shr 16 and 255) + 0.7152f * (p shr 8 and 255) + 0.0722f * (p and 255)) / 255f
            }
            lumas.sort()
            val median = lumas[lumas.size / 2]
            val bright = lumas[lumas.size * 95 / 100]
            println("neon wide road after $steps steps: median $median, 95th percentile $bright")
            assertTrue(median < DARK_ROAD, "the wide road reads as a lit wash: median $median")
            assertTrue(bright > STREAK_CONTRAST * median, "the road's light is not in streaks: $bright against $median")
        }
    }

    @Test fun theOpenLanesLeftOfTheSunsColumnStayDark() {
        // A strip of the left lanes, between the edge line and the centre dashes, holds no bars of light.
        for (steps in listOf(150, 300)) {
            val image = RenderHarness.render(NeonLoFi(), 416, 234, steps, VizPalette.Artist, RenderHarness.Song.Lively)
            val lumas = ArrayList<Float>()
            for (y in (image.height * 0.75f).toInt() until image.height)
                for (x in (image.width * 0.12f).toInt() until (image.width * 0.36f).toInt()) {
                    val p = image.getRGB(x, y)
                    lumas += (0.2126f * (p shr 16 and 255) + 0.7152f * (p shr 8 and 255) + 0.0722f * (p and 255)) / 255f
                }
            lumas.sort()
            val median = lumas[lumas.size / 2]
            val bright = lumas[lumas.size * 9 / 10]
            println("neon open lanes after $steps steps: median $median, 90th percentile $bright")
            assertTrue(median < LANE_MEDIAN, "the open lanes are lit: median $median")
            assertTrue(bright < LANE_BRIGHT, "the open lanes carry bars of light: 90th percentile $bright")
        }
    }

    private companion object {
        /** The target's open-lane strip reads a median of 0.073 and a 90th percentile of 0.105. */
        const val LANE_MEDIAN = 0.12f
        /** Streaks across the lanes, as in an earlier version, lift the 90th percentile to 0.27 to 0.34. */
        const val LANE_BRIGHT = 0.15f
        /** The target still's lower road has a median luma of 0.10; the old warm wash read 0.15 to 0.16. */
        const val DARK_ROAD = 0.13f
        /** The target's bright streaks stand at 3.8 times the median; the old wash reached 2.4. */
        const val STREAK_CONTRAST = 3f
    }
}
