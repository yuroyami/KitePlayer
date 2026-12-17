package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.viz.DirectedVisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every ordered pair of drawings through one real directed change, in the Artist palette (#1048).
 *
 * Each pair runs a [VizDirector] over its two drawings through [DirectedVisualizerSurface], with
 * the finishing pass on, at a small size. During the change no frame may throw or come out blank,
 * no saturated red may flash, general flashes stay inside the policy, and each slot draws its
 * drawing in that drawing's own look. The shader drawings run their runtime shaders here, as the
 * JVM's Skia runs them.
 *
 * The gate runs a fixed sample of 24 pairs, in about two minutes, in which every drawing leaves
 * and arrives. Set `AUDIOVIZ_ALL_PAIRS` to run all 240, in about nine minutes.
 */
class TransitionPairsTest {

    init { useSkiaGraphics() }

    @Test
    fun everyPairChangesCleanly() {
        val names = VizCatalog.create().map { it.name }
        assertEquals(16, names.size, "the catalogue on the JVM")
        assertTrue(VizCatalog.create().count { it is ShaderPreset } >= 3, "the shader drawings run on the JVM")
        val all = System.getenv("AUDIOVIZ_ALL_PAIRS") != null
        val pairs = if (all) {
            names.indices.flatMap { a -> names.indices.filter { it != a }.map { a to it } }
        } else {
            // Each drawing to the next in catalogue order, so each leaves and arrives once, plus eight pairs five apart.
            names.indices.map { it to (it + 1) % names.size } + names.indices.filter { it % 2 == 0 }.map { it to (it + 5) % names.size }
        }
        val started = System.nanoTime()
        val problems = ArrayList<String>()
        val solo = HashMap<Int, Reading>()
        println("pair                                   way           flashes red  frames")
        for ((a, b) in pairs) {
            // The way follows the pair, so the sample and the full run read a pair alike.
            val way = WAYS[(a + b) % WAYS.size]
            val reading = runPair(a, b, way)
            val label = "${names[a]} > ${names[b]}"
            println("  ${label.padEnd(36)} ${reading.way.padEnd(13)} ${reading.flashes.toString().padStart(7)} ${reading.red.toString().padStart(3)}  ${reading.changeFrames}")
            problems += reading.problems.map { "$label: $it" }
            if (reading.red > (KNOWN_RED[label] ?: 0)) {
                problems += "$label (${reading.way}): ${reading.red} saturated red flashes a second during the change"
            }
            if (reading.flashes > FlashCaptureTest.MOST) {
                // A drawing that flashes too often alone is its own issue (#971), not the change's.
                val alone = maxOf(solo.getOrPut(a) { runAlone(a) }.flashes, solo.getOrPut(b) { runAlone(b) }.flashes)
                val known = KNOWN[label]
                when {
                    reading.flashes <= alone -> println("    over the policy, but no more than alone ($alone), #971")
                    known != null && reading.flashes <= known -> println("    over the policy and over alone ($alone), a known pair (#971)")
                    else -> problems += "$label (${reading.way}): ${reading.flashes} flashes a second during the change, $alone at most alone"
                }
            }
        }
        println("${pairs.size} pairs in ${(System.nanoTime() - started) / 1_000_000_000} s")
        assertTrue(problems.isEmpty(), "changes of drawing that fail:\n" + problems.joinToString("\n"))
    }

    /**
     * Pipe's glow stays on Pipe's side of a change. When the finishing pass of the drawing on screen
     * covered both sides, Pipe's glow lay over Silk's red print and switched off as the change ended,
     * one saturated red flash (#1048).
     */
    @Test
    fun eachDrawingKeepsItsOwnFinishingPassThroughAChange() {
        val names = VizCatalog.create().map { it.name }
        val pipe = names.indexOf("Pipe")
        val silk = names.indexOf("Silk")
        for ((a, b) in listOf(pipe to silk, silk to pipe)) {
            val reading = runPair(a, b, VizTransition.Iris)
            val label = "${names[a]} > ${names[b]}"
            println("  $label ${reading.way}: ${reading.flashes} flashes, ${reading.red} red")
            assertTrue(reading.problems.isEmpty(), "$label: ${reading.problems}")
            assertEquals(0, reading.red, "$label: saturated red flashes a second during the change")
        }
    }

    /**
     * The zoom's arriving drawing settles before the change ends. While it still glided at full
     * strength, Contour's fine lines swept across the cells and flashed four times a second (#1048).
     * Not in the gate's sample, so it runs here.
     */
    @Test
    fun zoomIntoContourStaysInsideThePolicy() {
        val names = VizCatalog.create().map { it.name }
        val reading = runPair(names.indexOf("Bars"), names.indexOf("Contour"), VizTransition.ZoomThrough)
        println("  Bars > Contour ${reading.way}: ${reading.flashes} flashes, ${reading.red} red")
        assertTrue(reading.problems.isEmpty(), "${reading.problems}")
        assertEquals("ZoomThrough", reading.way)
        assertTrue(reading.flashes <= FlashCaptureTest.MOST, "${reading.flashes} flashes a second during the change")
    }

    /**
     * A drawing that paints the whole screen arrives mixed as the picture it shows alone. When its
     * front faded apart from its echo, Alchemy 1's front lay over its own half-faded ink and lit it,
     * and these two changes into Alchemy 1 flashed four times a second near their end (#1048).
     */
    @Test
    fun changesIntoAlchemy1StayInsideThePolicy() {
        val names = VizCatalog.create().map { it.name }
        val alchemy = names.indexOf("Alchemy 1")
        for ((from, way) in listOf("Fracture" to VizTransition.ZoomThrough, "Iris" to VizTransition.Iris)) {
            val reading = runPair(names.indexOf(from), alchemy, way)
            println("  $from > Alchemy 1 ${reading.way}: ${reading.flashes} flashes, ${reading.red} red")
            assertTrue(reading.problems.isEmpty(), "$from > Alchemy 1: ${reading.problems}")
            assertEquals(0, reading.red, "$from > Alchemy 1: saturated red flashes a second during the change")
            assertTrue(reading.flashes <= FlashCaptureTest.MOST, "$from > Alchemy 1: ${reading.flashes} flashes a second during the change")
        }
    }

    private class Reading(val way: String, val flashes: Int, val red: Int, val changeFrames: Int, val problems: List<String>)

    /** Runs one change from drawing [a] to drawing [b] of a fresh catalogue, asking for [way]. */
    private fun runPair(a: Int, b: Int, way: VizTransition): Reading {
        val catalogue = VizCatalog.create()
        val from = catalogue[a]
        val to = catalogue[b]
        val director = VizDirector(listOf(from, to), seed = 5L, minimumHoldSeconds = HOLD).apply {
            maximumHoldSeconds = HOLD
            preferred = way
            startWith(from.name)
        }
        val problems = ArrayList<String>()
        for (drawing in listOf(from, to)) {
            if (artistLookOf(drawing) == null) problems += "${drawing.name} has no Artist look of its own"
        }
        director.onSlotLooks = { showing, shown, arriving, arrivingShown ->
            if (shown !== paletteFor(VizPalette.Artist, showing)) problems += "${showing.name} on screen in ${shown.name}"
            if (arriving != null && arrivingShown !== paletteFor(VizPalette.Artist, arriving)) {
                problems += "${arriving.name} arriving in ${arrivingShown?.name}"
            }
        }
        var used = ""
        var started = -1
        var ended = -1
        val counts = run(director, problems) { step ->
            if (director.changing && started < 0) {
                started = step
                used = director.transition.name
            }
            if (started >= 0 && ended < 0 && !director.changing) ended = step
            when {
                started < 0 -> Window.Before
                ended < 0 || step < ended + TAIL -> Window.During
                else -> Window.Done
            }
        }
        if (started < 0) problems += "the director never changed drawing"
        else if (ended < 0) problems += "the change never finished"
        return Reading(used, counts.first, counts.second, if (ended > 0) ended - started else -1, problems.distinct().take(5))
    }

    /** The flashes of drawing [index] alone, over as many frames as a pair takes. */
    private fun runAlone(index: Int): Reading {
        val drawing = VizCatalog.create()[index]
        val director = VizDirector(listOf(drawing), seed = 5L, minimumHoldSeconds = 600f).apply { startWith(drawing.name) }
        val problems = ArrayList<String>()
        val counts = run(director, problems) { step -> if (step < (LONGEST * 60f).toInt()) Window.During else Window.Done }
        return Reading("alone", counts.first, counts.second, -1, problems)
    }

    private enum class Window { Before, During, Done }

    /**
     * Renders [director] on the drum loop until [window] says done, and answers the most general
     * and saturated red flashes a second seen while it said during. Problems with a frame go to [problems].
     */
    private fun run(director: VizDirector, problems: MutableList<String>, window: (Int) -> Window): Pair<Int, Int> {
        val player = SongPlayer(SyntheticSong.drumLoop(LONGEST + 6f))
        val quality = RenderQuality(dynamic = false)
        var current = player.latest
        val scene = ImageComposeScene(WIDTH, HEIGHT, Density(1f), content = {
            // A fixed quality, so the governor's wall clock does not change what is drawn from run to run.
            DirectedVisualizerSurface(director, { current }, VizPalette.Artist, Modifier.fillMaxSize(), quality = quality)
        })
        val counter = FlashCaptureTest.CellFlashes(WIDTH, HEIGHT)
        val redCounter = FlashCaptureTest.redCellFlashes(WIDTH, HEIGHT)
        val light = FloatArray(WIDTH * HEIGHT)
        val red = FloatArray(WIDTH * HEIGHT)
        val pixels = IntArray(WIDTH * HEIGHT)
        var most = 0
        var mostRed = 0
        var nanos = 0L
        try {
            for (step in 0 until (LONGEST * 60f).toInt() + 120) {
                current = player.next(1f / 60f)
                nanos += 16_666_667L
                val image = try {
                    scene.render(nanos).toComposeImageBitmap()
                } catch (failure: Throwable) {
                    problems += "frame $step threw ${failure::class.simpleName}: ${failure.message}"
                    return most to mostRed
                }
                val place = window(step)
                if (place == Window.Done) break
                image.readPixels(pixels)
                for (i in pixels.indices) {
                    light[i] = FlashCaptureTest.luma(pixels[i])
                    red[i] = FlashCaptureTest.redness(pixels[i])
                }
                counter.add(light, 1f / 60f)
                redCounter.add(red, 1f / 60f)
                if (place == Window.During) {
                    if (!director.progress.isFinite()) problems += "progress ${director.progress} at frame $step"
                    // A frame of one colour, or none at all, is a blank frame: a NaN in a drawing's
                    // geometry or colour leaves nothing drawn.
                    if (pixels.all { it == pixels[0] }) problems += "blank frame at $step (#${(pixels[0].toLong() and 0xFFFFFFFFL).toString(16)}, " +
                        if (director.changing) "progress ${director.progress})" else "after the change, ${director.current.name} alone)"
                    most = maxOf(most, counter.recent)
                    mostRed = maxOf(mostRed, redCounter.recent)
                }
            }
        } finally {
            scene.close()
        }
        return most to mostRed
    }

    private companion object {
        const val WIDTH = 96
        const val HEIGHT = 54

        /** Seconds the first drawing holds before the change, enough for the flash counter's history. */
        const val HOLD = 1.5f

        /** The longest run of one pair: the hold, the longest change and spare time. */
        const val LONGEST = 9f

        /** Frames after the change still read: the flash counter compares with the picture 0.3 s back. */
        const val TAIL = 18

        /**
         * Pairs whose change flashes more than the policy and more than either drawing alone, with
         * the most allowed until #971 is decided. None today. Remove a pair when it reads inside the
         * policy.
         */
        val KNOWN: Map<String, Int> = emptyMap()

        /**
         * Pairs whose change flashes saturated red, with the most allowed. None today: each drawing
         * of a change keeps its own finishing pass on its own side (#1048).
         */
        val KNOWN_RED: Map<String, Int> = emptyMap()

        /**
         * The ways asked for, one per pair. A drawing that cannot arrive a way arrives its own way:
         * none offers the hand-off today, so those pairs choose by the music.
         */
        val WAYS = listOf(
            VizTransition.Crossfade, VizTransition.NoiseWipe, VizTransition.Iris,
            VizTransition.ZoomThrough, VizTransition.WarpHandoff,
        )
    }
}
