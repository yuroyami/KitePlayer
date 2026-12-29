package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import io.github.yuroyami.kiteplayer.audioviz.viz.DirectedVisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.VisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDirector
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every drawing captured through the real surface, with the finishing pass on, and counted.
 *
 * This is the captured-output half of the flash policy. The guard in the surface is the runtime
 * half; neither replaces the other. What is measured here is the composed frame, after the glow,
 * the grain and the rest of the finishing pass, which is what a viewer sees.
 *
 * The fixture is 200 beats a minute with hits on the half beat, which is the fastest ordinary
 * music a drawing will meet, plus the drum loop for a second reading.
 */
class FlashCaptureTest {

    init { useSkiaGraphics() }

    private val width = 160
    private val height = 100
    private val frames = 300

    @Test
    fun noDrawingFlashesMoreThanThePolicyAllows() {
        val problems = ArrayList<String>()
        println("flashes in the busiest second, fast fixture then drum loop")
        // AUDIOVIZ_SURVEY names the drawings to render, comma separated, for checking one of them.
        val chosen = System.getenv("AUDIOVIZ_SURVEY")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
        for (drawing in VizCatalog.create().filter { chosen == null || it.name in chosen }) {
            // The policy allows no saturated red flashing at all (#784), so every run is read for it (#1050).
            val fast = busiest(drawing, SyntheticSong.drumLoop(frames / 60f + 4f, beatsPerMinute = 200f))
            val fastSwing = swing
            clean(drawing, "at 200 BPM", problems)
            val loop = busiest(drawing, SyntheticSong.drumLoop(frames / 60f + 4f))
            clean(drawing, "on the drum loop", problems)
            val calm = busiest(drawing, SyntheticSong.drumLoop(frames / 60f + 4f, beatsPerMinute = 200f), reducedMotion = true)
            clean(drawing, "with reduced motion", problems)
            println("  ${drawing.name.padEnd(20)} $fast $loop calm $calm   swing ${(fastSwing * 100).toInt()} ${(swing * 100).toInt()}")
            read.clear()
            // Reduced motion has to bring the picture inside the policy and never make it worse.
            // It slows the reading a drawing sees rather than stopping the drawing, so it cannot
            // promise none at all: a drawing with its own fast actors still moves them.
            if (calm > fast + 1) problems += "${drawing.name}: $calm with reduced motion, $fast without"
        }
        assertTrue(problems.isEmpty(), "drawings whose finished picture flashes too often:\n" + problems.joinToString("\n"))
    }

    /**
     * Both rules read beyond the default look: every other palette, a phone in portrait with and
     * without reduced motion, every control at its highest value, and the canvas path of a drawing
     * that has one (#1050). The fixture is the fast drum loop of the main test.
     */
    @Test
    fun noPaletteSizeOrControlPassesTheLimits() {
        val problems = ArrayList<String>()
        val chosen = System.getenv("AUDIOVIZ_SURVEY")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
        val names = VizCatalog.create().map { it.name }.filter { chosen == null || it in chosen }
        val song = SyntheticSong.drumLoop(frames / 60f + 4f, beatsPerMinute = 200f)
        // A fresh instance for each run, so no run inherits the state or the controls of the last.
        fun fresh(name: String) = VizCatalog.create().first { it.name == name }
        for (name in names) {
            // Artist is read only for a drawing with a look of its own; for the rest it shows Prism.
            val own = io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf(fresh(name)) != null
            val palettes = if (own) VizPalette.entries + VizPalette.Artist else VizPalette.entries
            for (palette in palettes) {
                if (palette === VizPalette.Prism) continue
                val drawing = fresh(name)
                busiest(drawing, song, palette = palette)
                clean(drawing, "in ${palette.name}", problems)
            }
            for (calm in listOf(false, true)) {
                val drawing = fresh(name)
                busiest(drawing, song, reducedMotion = calm, wide = height, tall = width)
                clean(drawing, if (calm) "on a phone with reduced motion" else "on a phone", problems)
            }
            val strongest = fresh(name)
            if (strongest.params.isNotEmpty()) {
                for (param in strongest.params) param.value = param.max
                busiest(strongest, song)
                clean(strongest, "with every control at its highest", problems)
            }
            val portable = fresh(name)
            val forced = when (portable) {
                is io.github.yuroyami.kiteplayer.audioviz.viz.presets.Contour -> { portable.forcePortable = true; true }
                is io.github.yuroyami.kiteplayer.audioviz.viz.shader.NeonLoFi -> { portable.forcePortable = true; true }
                else -> false
            }
            if (forced) {
                busiest(portable, song)
                clean(portable, "on the canvas path", problems)
            }
            printRead(name)
        }
        assertTrue(problems.isEmpty(), "drawings that flash too often or in saturated red:\n" + problems.joinToString("\n"))
    }

    /**
     * A chord that is held, cut by a gate, or played in short notes (#1456). A drum loop never goes
     * quiet, so it does not show a drawing that follows the level down and up again.
     */
    @Test
    fun noChordFlashesMoreThanThePolicyAllows() {
        val songs = listOf("held" to 0f) + (3..8).map { "$it gates" to it.toFloat() }
        overTheCatalogue(songs.map { (name, gates) -> name to SyntheticSong.chord(CHORD_SECONDS + 4f, gates) } +
            ("staccato" to SyntheticSong.chord(CHORD_SECONDS + 4f, 4f, open = 0.2f)))
    }

    /** A loud song that breaks down and drops, which starts the largest changes of light (#1105). */
    @Test
    fun noDropFlashesMoreThanThePolicyAllows() {
        overTheCatalogue(listOf("drop" to SyntheticSong.breakdownAndDrop(DROP_SECONDS + 4f)), (DROP_SECONDS * 60f).toInt())
    }

    /** Ten seconds of a sample song, because real music is uneven where the loops repeat themselves (#1259). */
    @Test
    fun noSampleSongFlashesMoreThanThePolicyAllows() {
        overTheCatalogue(listOf("song" to sampleSong("hurry-up-2021.mp3", from = 40f, seconds = SONG_SECONDS + 4f)), (SONG_SECONDS * 60f).toInt())
    }

    /** The palette changed twice a second, through all of them (#1105). */
    @Test
    fun repeatedPaletteChangesStayInsideThePolicy() {
        val palettes = VizPalette.entries + VizPalette.Artist
        overTheCatalogue(listOf("palettes" to SyntheticSong.drumLoop(CHORD_SECONDS + 4f)), paletteAt = { palettes[it / 30 % palettes.size] })
    }

    /** Runs every drawing over every one of [songs], in Artist, and fails on each count over its limit. */
    private fun overTheCatalogue(
        songs: List<Pair<String, FloatArray>>,
        count: Int = (CHORD_SECONDS * 60f).toInt(),
        paletteAt: (Int) -> VizPalette = { VizPalette.Artist },
    ) {
        val chosen = System.getenv("AUDIOVIZ_SURVEY")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
        val names = VizCatalog.create().map { it.name }.filter { chosen == null || it in chosen }
        val problems = RenderHarness.inParallel(names) { name ->
            val found = ArrayList<String>()
            // A reader of its own, because the counts of the last run are fields.
            val reader = FlashCaptureTest()
            for ((song, samples) in songs) {
                val drawing = VizCatalog.create().first { it.name == name }
                var step = 0
                val palette = mutableStateOf(paletteAt(0))
                reader.capture(samples, count, onFrame = { palette.value = paletteAt(++step) }) { frame ->
                    VisualizerSurface(drawing, frame, palette.value, Modifier.fillMaxSize())
                }
                reader.clean(drawing, song, found)
            }
            reader.printRead(name)
            found
        }.flatten()
        assertTrue(problems.isEmpty(), "drawings that flash too often or in saturated red:\n" + problems.joinToString("\n"))
    }

    /**
     * The red rule read across changes of drawing: a director with short holds walks through the
     * catalogue on the drum loop, so outgoing and incoming drawings share frames (#1050). Sunset is
     * the warmest palette, Prism the default.
     */
    @Test
    fun noTransitionFlashesSaturatedRed() {
        val problems = ArrayList<String>()
        for (palette in listOf(VizPalette.Prism, VizPalette.Sunset)) {
            val director = VizDirector(VizCatalog.create(), seed = 11L, minimumHoldSeconds = 2f).apply { maximumHoldSeconds = 2f }
            val shown = LinkedHashSet<String>()
            val song = SyntheticSong.drumLoop(TRANSITION_SECONDS + 4f)
            capture(song, (TRANSITION_SECONDS * 60f).toInt(), onFrame = { shown += director.current.name }) { frame ->
                DirectedVisualizerSurface(director, frame, palette, Modifier.fillMaxSize())
            }
            println("  transitions in ${palette.name}: ${shown.size} drawings shown, $redFlashesSeen red flashes a second at most")
            assertTrue(shown.size >= 4, "the director must change drawing several times, showed only $shown")
            if (redFlashesSeen > 0) problems += "transitions in ${palette.name} through $shown: $redFlashesSeen saturated red flashes a second"
        }
        assertTrue(problems.isEmpty(), "changes of drawing that flash saturated red:\n" + problems.joinToString("\n"))
    }

    /**
     * The red rule across the change between a dark drawing, Bars, and a light print, Silk, in both
     * directions, in Artist, Sunset and Prism (#1058).
     */
    @Test
    fun barsAndSilkChangeWithoutSaturatedRed() {
        val problems = ArrayList<String>()
        for (palette in listOf(VizPalette.Artist, VizPalette.Sunset, VizPalette.Prism)) {
            val pair = VizCatalog.create().filter { it.name == "Bars" || it.name == "Silk" }
            val director = VizDirector(pair, seed = 3L, minimumHoldSeconds = 2f).apply { maximumHoldSeconds = 2f }
            val shown = ArrayList<String>()
            val song = SyntheticSong.drumLoop(TRANSITION_SECONDS + 4f)
            capture(song, (TRANSITION_SECONDS * 60f).toInt(), onFrame = {
                if (shown.lastOrNull() != director.current.name) shown += director.current.name
            }) { frame ->
                DirectedVisualizerSurface(director, frame, palette, Modifier.fillMaxSize())
            }
            println("  Bars and Silk in ${palette.name}: shown $shown, $redFlashesSeen red flashes a second at most")
            assertTrue(shown.size >= 3, "the director must change both ways between Bars and Silk, showed only $shown")
            if (redFlashesSeen > 0) problems += "Bars and Silk in ${palette.name}: $redFlashesSeen saturated red flashes a second"
        }
        assertTrue(problems.isEmpty(), "changes between Bars and Silk that flash saturated red:\n" + problems.joinToString("\n"))
    }

    /** Adds a problem when the last run passed either limit: three flashes a second, and no red one at all (#784, #1105). */
    private fun clean(drawing: Visualization, where: String, problems: MutableList<String>) {
        read += "$where $flashesSeen/$redFlashesSeen"
        if (flashesSeen > MOST) problems += "${drawing.name}: $flashesSeen flashes a second $where"
        if (redFlashesSeen > 0) problems += "${drawing.name}: $redFlashesSeen saturated red flashes a second $where"
    }

    /** The largest share of the picture that swung together in the last run. Diagnostics. */
    private var swing = 0f

    /** The most flashes in a second of the last run. */
    private var flashesSeen = 0

    /** Every case read since the last print, as flashes and red flashes. */
    private val read = ArrayList<String>()

    private fun printRead(name: String) {
        println("  ${name.padEnd(20)} ${read.joinToString(", ")}")
        read.clear()
    }

    /** The most saturated red flashes in a second of the last run (#784). */
    private var redFlashesSeen = 0

    /**
     * Counts flashes the way a flash analyser does: by area, not by the picture's average.
     *
     * A flash is a pair of opposing changes of at least 0.10 in relative luminance over enough of
     * the screen. Taking the average of the whole frame instead reads a drawing whose bars grow on
     * the beat as a flash, because more of the screen is covered, which is a size change and not a
     * flash. This keeps the last turning frame and asks how much of the picture has since moved
     * the same way by at least the step.
     *
     * The area that counts here is [AREA], a tenth of the picture. That is more than WCAG excuses,
     * a quarter of a ten degree field or 2.8 % of the screen, so this reading relies on an area
     * exception that the policy refuses. The captured-output survey reads [CellFlashes] (#971).
     */
    internal class AreaFlashes(
        /** The change that is one leg of a flash. */
        private val step: Float = STEP,
        /** A change whose darker state is at or above this does not count; above 1 counts every one. */
        private val dark: Float = DARK,
    ) {
        // A ring of frames from the last [QUICK] seconds, written round rather than allocated: a
        // fresh copy every frame is four gigabytes of rubbish over one catalogue.
        private var ring: Array<FloatArray>? = null
        private var written = 0
        private var seconds = 0f

        /** Each pixel's last swing, 1 up, -1 down, 0 none yet. */
        private var ways: ByteArray? = null

        /** Each pixel's last [TURNS_KEPT] turns, by time, written round. */
        private var turns: FloatArray? = null
        private var turnCount: IntArray? = null

        var widest = 0f
            private set

        /**
         * The most flashes in the last second over at least [AREA] of the picture: the largest
         * count that a tenth of the pixels reached, each counting its own pairs of opposing swings.
         */
        var recent: Int = 0
            private set

        /** The cell that [recent] counts, row by row from the top left. */
        var busiest: Int = 0
            private set

        /**
         * Reads one frame, and records a turn at each pixel that has swung the other way since
         * [QUICK] ago.
         *
         * Comparing with the picture a fixed time back is the definition itself: a change of at
         * least the step, over at least the area, inside the time a flash takes. Comparing with the
         * last turning point instead cannot tell a jump after a long rest from a slow drift, and
         * gets both wrong.
         */
        fun add(light: FloatArray, deltaSeconds: Float) {
            seconds += deltaSeconds
            val depth = (QUICK / deltaSeconds).toInt().coerceAtLeast(1)
            val frames = ring ?: Array(depth + 1) { FloatArray(light.size) }.also { ring = it }
            light.copyInto(frames[written % frames.size])
            written++
            if (written <= depth) {
                recent = 0
                return
            }
            val then = frames[(written - 1 - depth) % frames.size]
            val way = ways ?: ByteArray(light.size).also { ways = it }
            val times = turns ?: FloatArray(light.size * TURNS_KEPT).also { turns = it }
            val counts = turnCount ?: IntArray(light.size).also { turnCount = it }
            // How many pixels reached each count of flashes in the last second.
            val reached = IntArray(TURNS_KEPT / 2 + 1)
            var up = 0
            var down = 0
            for (index in light.indices) {
                val was = then[index]
                val now = light[index]
                if (minOf(was, now) < dark) {
                    val swing: Byte = when {
                        now - was >= step -> 1
                        was - now >= step -> -1
                        else -> 0
                    }
                    if (swing > 0) up++ else if (swing < 0) down++
                    // A pixel turns when it swings the other way from its last swing: one leg of
                    // a flash at that place. Counted per pixel, a pattern that inverts in place, a
                    // checkerboard or a red and blue swap, flashes over all of it, where the net of
                    // the whole frame came to about nothing (#783). One leg that reaches the
                    // pixels over two frames is still one turn of each. A pattern travelling
                    // slowly turns no pixel, because none swings a whole step in a flash's time.
                    if (swing.toInt() != 0) {
                        if (way[index].toInt() != 0 && way[index] != swing) {
                            times[index * TURNS_KEPT + counts[index] % TURNS_KEPT] = seconds
                            counts[index]++
                        }
                        way[index] = swing
                    }
                }
                // Two turns in the last second are one flash there.
                var inSecond = 0
                val kept = minOf(counts[index], TURNS_KEPT)
                for (k in 0 until kept) if (seconds - times[index * TURNS_KEPT + k] < SECOND) inSecond++
                reached[minOf(inSecond / 2, reached.size - 1)]++
            }
            val share = (up - down).toFloat() / light.size
            val size = if (share < 0f) -share else share
            if (size > widest) widest = size
            // From the most flashes down, the first count a tenth of the picture reached.
            var atLeast = 0
            recent = 0
            for (count in reached.size - 1 downTo 1) {
                atLeast += reached[count]
                if (atLeast >= AREA * light.size) {
                    recent = count
                    break
                }
            }
        }
    }

    /**
     * Counts flashes per cell of the flash guard's grid, with the pixels of a cell turning together
     * (#971).
     *
     * Each pixel turns as in [AreaFlashes]: it swings by at least the step against the picture of
     * [QUICK] ago, the other way from its last swing. A cell of the 16 by 9 grid makes one leg of a
     * flash when a quarter of its pixels turn the same way within two frames. A frame gives a cell
     * at most one leg, and the turns that made it are used up, so two groups that turn opposite
     * ways at once are one leg, not a flash. Legs of a cell alternate, and two legs are a flash.
     *
     * [recent] is the most flashes of any one cell in the last second. A quarter of a cell is
     * 0.17 % of the picture, far under the 2.8 % that WCAG excuses. Pixels that flash at different
     * moments do not add up, so moving detail is not a flash.
     */
    internal class CellFlashes(
        private val width: Int,
        private val height: Int,
        /** The change that turns a pixel. */
        private val step: Float = STEP,
        /** A change whose darker state is at or above this does not count; above 1 counts every one. */
        private val dark: Float = DARK,
    ) {
        private val cells = GRID_COLUMNS * GRID_ROWS
        private val cellOf = IntArray(width * height) { index ->
            val column = (index % width) * GRID_COLUMNS / width
            val row = (index / width) * GRID_ROWS / height
            row * GRID_COLUMNS + column
        }
        /** A quarter of each cell's pixels, rounded up. */
        private val quarter = IntArray(cells).also { counts ->
            for (cell in cellOf) counts[cell]++
            for (cell in counts.indices) counts[cell] = (counts[cell] + 3) / 4
        }

        private var ring: Array<FloatArray>? = null
        private var written = 0
        private var seconds = 0f
        private val ways = ByteArray(width * height)

        // Turns of each cell this frame and last frame, by way, that no leg has used yet.
        private val upNow = IntArray(cells)
        private val downNow = IntArray(cells)
        private val upBefore = IntArray(cells)
        private val downBefore = IntArray(cells)

        /** Each cell's last leg, 1 up, -1 down, 0 none yet. */
        private val lastLeg = ByteArray(cells)
        private val legTimes = FloatArray(cells * TURNS_KEPT)
        private val legCounts = IntArray(cells)

        var widest = 0f
            private set

        /** The most flashes of any one cell in the last second. */
        var recent: Int = 0
            private set

        /** The cell that [recent] counts, row by row from the top left. */
        var busiest: Int = 0
            private set

        fun add(light: FloatArray, deltaSeconds: Float) {
            require(light.size == width * height) { "a frame of ${light.size} pixels, not $width by $height" }
            seconds += deltaSeconds
            val depth = (QUICK / deltaSeconds).toInt().coerceAtLeast(1)
            val frames = ring ?: Array(depth + 1) { FloatArray(light.size) }.also { ring = it }
            light.copyInto(frames[written % frames.size])
            written++
            if (written <= depth) {
                recent = 0
                return
            }
            val then = frames[(written - 1 - depth) % frames.size]
            upNow.fill(0)
            downNow.fill(0)
            var up = 0
            var down = 0
            for (index in light.indices) {
                val was = then[index]
                val now = light[index]
                if (minOf(was, now) >= dark) continue
                val swing: Byte = when {
                    now - was >= step -> 1
                    was - now >= step -> -1
                    else -> 0
                }
                if (swing.toInt() == 0) continue
                if (swing > 0) up++ else down++
                if (ways[index].toInt() != 0 && ways[index] != swing) {
                    if (swing > 0) upNow[cellOf[index]]++ else downNow[cellOf[index]]++
                }
                ways[index] = swing
            }
            val share = (up - down).toFloat() / light.size
            if (kotlin.math.abs(share) > widest) widest = kotlin.math.abs(share)
            recent = 0
            for (cell in 0 until cells) {
                val ups = upNow[cell] + upBefore[cell]
                val downs = downNow[cell] + downBefore[cell]
                val last = lastLeg[cell].toInt()
                val upLeg = ups >= quarter[cell] && last != 1
                val downLeg = downs >= quarter[cell] && last != -1
                if (upLeg || downLeg) {
                    lastLeg[cell] = if (upLeg && (!downLeg || ups >= downs)) 1 else -1
                    legTimes[cell * TURNS_KEPT + legCounts[cell] % TURNS_KEPT] = seconds
                    legCounts[cell]++
                    // The turns that made this leg are used up, both ways.
                    upBefore[cell] = 0
                    downBefore[cell] = 0
                } else {
                    upBefore[cell] = upNow[cell]
                    downBefore[cell] = downNow[cell]
                }
                var inSecond = 0
                val kept = minOf(legCounts[cell], TURNS_KEPT)
                for (k in 0 until kept) if (seconds - legTimes[cell * TURNS_KEPT + k] < SECOND) inSecond++
                if (inSecond / 2 > recent) {
                    recent = inSecond / 2
                    busiest = cell
                }
            }
        }
    }

    /** Flashes in the busiest rolling second of a run of [drawing] against [samples]. */
    private fun busiest(
        drawing: Visualization,
        samples: FloatArray,
        reducedMotion: Boolean = false,
        palette: VizPalette = VizPalette.Prism,
        wide: Int = width,
        tall: Int = height,
    ): Int {
        return capture(samples, frames, wide, tall) { frame ->
            VisualizerSurface(
                visualization = drawing,
                frame = frame,
                palette = palette,
                modifier = Modifier.fillMaxSize(),
                reducedMotion = reducedMotion,
            )
        }
    }

    /** Renders [content] for [count] frames of [samples] and answers the busiest second's flashes. */
    private fun capture(
        samples: FloatArray,
        count: Int,
        wide: Int = width,
        tall: Int = height,
        onFrame: () -> Unit = {},
        content: @Composable (() -> SpectrumFrame) -> Unit,
    ): Int {
        val width = wide
        val height = tall
        val player = SongPlayer(samples)
        var current = player.latest
        // Compose keeps one table of node kinds for the process and does not lock it, and the catalogue renders on several threads.
        val scene = synchronized(SCENES) {
            ImageComposeScene(width, height, Density(1f), content = { content { current } }).also { it.render(0L).close() }
        }
        val counter = CellFlashes(width, height)
        val redCounter = redCellFlashes(width, height)
        var most = 0
        var mostRed = 0
        val light = FloatArray(width * height)
        val red = FloatArray(width * height)
        var nanos = 0L
        val pixels = IntArray(width * height)
        repeat(count) {
            current = player.next(1f / 60f)
            nanos += 16_666_667L
            val image = scene.render(nanos).toComposeImageBitmap()
            onFrame()
            image.readPixels(pixels)
            for (index in pixels.indices) {
                light[index] = luma(pixels[index])
                red[index] = redness(pixels[index])
            }
            counter.add(light, 1f / 60f)
            redCounter.add(red, 1f / 60f)
            if (counter.recent > most) most = counter.recent
            if (redCounter.recent > mostRed) mostRed = redCounter.recent
        }
        scene.close()
        swing = counter.widest
        redFlashesSeen = mostRed
        flashesSeen = most
        return most
    }



    internal companion object {
        private val SCENES = Any()

        /** The project's policy: at most three in any rolling second, with no area exception. */
        const val MOST = 3

        /** Seconds the transition run lasts: long enough for a director with two second holds to change several times. */
        const val TRANSITION_SECONDS = 20f
        const val CHORD_SECONDS = 8f
        const val SONG_SECONDS = 10f
        const val DROP_SECONDS = 14f

        /** The opposing change in relative luminance that makes a leg of a flash. WCAG 2.2. */
        const val STEP = 0.10f

        /** The state above which a change of [STEP] does not count. WCAG 2.2. */
        const val DARK = 0.80f

        /** How much of the picture has to swing together. A tenth. *Judgement.* */
        const val AREA = 0.10f

        /**
         * The rolling window, a hair under a second.
         *
         * A sixtieth of a second adds up to 0.99999994 over sixty frames, so a window of exactly
         * one second still holds the flash from a second ago and a six a second train counts seven.
         */
        const val SECOND = 0.999f

        /**
         * How quickly the swing has to cross the step to be a flash rather than a drift, in
         * seconds. Three flashes a second is six crossings a second, so anything slower than this
         * is slower than the policy counts. *Judgement.*
         */
        const val QUICK = 0.3f

        /**
         * The red rule of WCAG 2.2: a change of more than 20 on its scale of 320 in R - G - B, in
         * linear light, between states whose red is saturated, with no bright-state limit (#784).
         */
        const val RED_STEP = 20f / 320f

        /** Red at least this share of R + G + B is saturated red. WCAG 2.2. */
        const val RED_SHARE = 0.8f

        /** A counter for [redness] traces, with the red rule's own step and no bright-state limit. */
        fun redFlashes(): AreaFlashes = AreaFlashes(step = RED_STEP, dark = Float.MAX_VALUE)

        /** The per-cell counter for [redness] traces, with the red rule's step and no bright-state limit. */
        fun redCellFlashes(width: Int, height: Int): CellFlashes =
            CellFlashes(width, height, step = RED_STEP, dark = Float.MAX_VALUE)

        /** How saturated a red one sRGB pixel is: R - G - B in linear light when red is saturated, else 0. */
        fun redness(pixel: Int): Float {
            val r = LINEAR[pixel shr 16 and 0xFF]
            val g = LINEAR[pixel shr 8 and 0xFF]
            val b = LINEAR[pixel and 0xFF]
            val sum = r + g + b
            return if (sum > 0f && r / sum >= RED_SHARE) maxOf(0f, r - g - b) else 0f
        }

        /** The flash guard's grid, `VideoFlashGuard.COLUMNS` by `VideoFlashGuard.ROWS` (#971). */
        const val GRID_COLUMNS = 16
        const val GRID_ROWS = 9

        /** Turns kept per pixel: sixteen, so up to eight flashes a second read as what they are. */
        const val TURNS_KEPT = 16

        /**
         * Relative luminance of one sRGB pixel, as WCAG 2.2 defines it: each channel decoded to
         * linear light first, then weighted (#782). Weighting the encoded values put the 0.80 limit
         * of the darker state at a linear 0.60, so a swap between grey 210 and white was skipped,
         * and read a swing between grey 178 and 198 as 0.078 where it is 0.12.
         */
        fun luma(pixel: Int): Float =
            0.2126f * LINEAR[pixel shr 16 and 0xFF] + 0.7152f * LINEAR[pixel shr 8 and 0xFF] + 0.0722f * LINEAR[pixel and 0xFF]

        /** Each 8-bit sRGB value in linear light, through the sRGB transfer function. */
        private val LINEAR = FloatArray(256) { code ->
            val x = code / 255f
            if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).let { Math.pow(it.toDouble(), 2.4).toFloat() }
        }
    }
}
