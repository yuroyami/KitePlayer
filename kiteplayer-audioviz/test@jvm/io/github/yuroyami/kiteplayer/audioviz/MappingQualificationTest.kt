package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSilence
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.ShaderPreset
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Four renders of every drawing, with real analysis, that answer what a still cannot.
 *
 * Silence against music says whether the audio drives the picture at all. Loud against quiet says
 * whether a loud passage looks louder. A held tone says whether a drawing invents a beat. The same
 * loop a quarter of a second late says whether the picture follows this audio or merely looks
 * musical. None of them establishes that a viewer sees the music cause the picture; that review is
 * done by people.
 */
class MappingQualificationTest {

    init { useSkiaGraphics() }

    private val delta = 1f / 60f

    /** A shader draws every pixel on the processor here, so it gets a smaller canvas. */
    private fun sizeOf(drawing: Visualization): Pair<Int, Int> =
        if (drawing is ShaderPreset) 64 to 40 else 128 to 80

    private class Run(
        val change: Float, val brightness: Float, val ink: Float,
        /** The steps whose change is a spike, and how big each one is. */
        val spikes: List<Pair<Int, Float>>,
        /** Each settled frame's luma histogram, for the paper-relative ink of a print (#1052). */
        val histograms: List<IntArray>,
    )

    /** Renders [drawing] against [samples] and measures the settled part of the run. */
    private fun run(drawing: Visualization, samples: FloatArray, settleSeconds: Float, frames: Int, side: FloatArray? = null): Run {
        val (width, height) = sizeOf(drawing)
        val player = SongPlayer(samples, side = side, referencePower = REFERENCE)
        val from = (settleSeconds * 60f).toInt()
        var previous: IntArray? = null
        val changes = ArrayList<Float>()
        var luma = 0f
        var ink = 0f
        var counted = 0
        val histograms = ArrayList<IntArray>()
        RenderHarness.forEachFrameOf(
            drawing, width, height, frames, VizPalette.Prism,
            source = { player.next(delta) },
        ) { bitmap, step ->
            if (step >= from) {
                val pixels = IntArray(width * height)
                bitmap.readPixels(pixels)
                previous?.let { changes += difference(it, pixels) }
                luma += meanLuma(pixels)
                ink += ink(pixels)
                histograms += PrintInk.histogram(pixels)
                counted++
                previous = pixels
            }
        }
        val mean = if (changes.isEmpty()) 0f else changes.sum() / changes.size
        val sorted = changes.sorted()
        val middle = if (sorted.isEmpty()) 0f else sorted[sorted.size / 2]
        val limit = maxOf(middle * 3f, 0.004f)
        val spikes = changes.indices.filter { changes[it] > limit }.map { from + it + 1 to changes[it] }
        return Run(mean, luma / counted.coerceAtLeast(1), ink / counted.coerceAtLeast(1), spikes, histograms)
    }

    @Test
    fun silenceIsFarQuieterThanMusic() {
        val rows = eachDrawing { index, drawing ->
            val mapping = checkNotNull(drawing.mapping)
            val music = run(DriverProbe.drawing(index), SyntheticSong.drumLoop(SECONDS), 2f, 360, SyntheticSong.drumLoopSide(SECONDS))
            val quiet = run(DriverProbe.drawing(index), SyntheticSong.silence(SECONDS), mapping.silenceSettleSeconds, 360)
            val share = if (music.change <= 0f) 1f else quiet.change / music.change
            val problems = ArrayList<String>()
            if (music.change < MINIMUM_MUSIC) problems += "the music render barely moves: ${round(music.change)}"
            if (share > 0.2f) problems += "silence is ${round(share)} of the music render"
            if (mapping.silence == VizSilence.Still && share > 0.05f) problems += "declared still, but ${round(share)}"
            Triple(drawing.name, "${round(music.change)} ${round(quiet.change)} ${round(share)}", problems)
        }
        println("silence against music: music change, silence change, share")
        val failures = report(rows, "mapping-silence")
        assertTrue(failures.isEmpty(), "drawings that do not answer the audio:\n" + failures.joinToString("\n"))
    }

    @Test
    fun aLoudPassageLooksLouderThanAQuietOne() {
        val loudSong = SyntheticSong.drumLoop(SECONDS)
        val quietSong = FloatArray(loudSong.size) { loudSong[it] * 0.25f }
        val loudSide = SyntheticSong.drumLoopSide(SECONDS)
        val quietSide = FloatArray(loudSide.size) { loudSide[it] * 0.25f }
        val rows = eachDrawing { index, drawing ->
            val loud = run(DriverProbe.drawing(index), loudSong, 2f, 300, loudSide)
            val quiet = run(DriverProbe.drawing(index), quietSong, 2f, 300, quietSide)
            val dark = maxOf(fall(loud.brightness, quiet.brightness), fall(loud.ink, quiet.ink))
            // A print measures its dark ink against its own paper, and only that (#1052).
            val print = drawing.name in PRINTS
            val inkLevel = PrintInk.inkLevel(loud.histograms + quiet.histograms)
            val loudPrint = PrintInk.ink(loud.histograms, inkLevel)
            val quietPrint = PrintInk.ink(quiet.histograms, inkLevel)
            val best = if (print) fall(loudPrint, quietPrint) else dark
            Triple(
                drawing.name,
                "light ${round(loud.brightness)} to ${round(quiet.brightness)}" +
                    " size ${round(loud.ink)} to ${round(quiet.ink)}" +
                    (if (print) " print ink ${round(loudPrint)} to ${round(quietPrint)}" else "") +
                    "  fall ${round(best)}",
                if (best >= LOUDER) emptyList() else listOf("fell only ${round(best)}"),
            )
        }
        println("loud against quiet, 12 dB apart with one fixed reference: light and size")
        val failures = report(rows, "mapping-loud")
        assertTrue(failures.isEmpty(), "drawings that hide how loud the music is:\n" + failures.joinToString("\n"))
    }

    @Test
    fun aHeldToneHasNoBeatTrain() {
        val tone = tone(SECONDS)
        val rows = eachDrawing { index, drawing ->
            val held = run(DriverProbe.drawing(index), tone, 2f, 360)
            val where = held.spikes.joinToString(" ") { "${it.first}:${round(it.second).trim()}" }
            Triple(
                drawing.name,
                "${held.spikes.size} spikes, change ${round(held.change)}  $where",
                if (held.spikes.size <= MOST_SPIKES) emptyList()
                else listOf("${held.spikes.size} spikes at $where"),
            )
        }
        println("held tone: spikes in the change between frames after the attack")
        val failures = report(rows, "mapping-held-tone")
        assertTrue(failures.isEmpty(), "drawings that invent a beat:\n" + failures.joinToString("\n"))
    }

    @Test
    fun theSameMusicALittleLateDrawsADifferentPicture() {
        // A drawing whose motion merely looks musical passes every other check here. This one asks
        // whether the picture follows this audio: the same loop a quarter of a second late must
        // not draw the same frames. Both runs start from the same reset, so the only difference
        // between them is when the drums land.
        val song = SyntheticSong.drumLoop(SECONDS)
        val late = (0.25f * 48_000).toInt()
        val shifted = FloatArray(song.size) { if (it < late) 0f else song[it - late] }
        val side = SyntheticSong.drumLoopSide(SECONDS)
        val shiftedSide = FloatArray(side.size) { if (it < late) 0f else side[it - late] }
        val rows = eachDrawing { index, drawing ->
            val aligned = frames(DriverProbe.drawing(index), song, 300, side)
            val behind = frames(DriverProbe.drawing(index), shifted, 300, shiftedSide)
            var sum = 0f
            for (step in aligned.indices) sum += difference(aligned[step], behind[step])
            val moved = sum / aligned.size
            Triple(
                drawing.name,
                round(moved),
                if (moved >= SHIFTED) emptyList() else listOf("the same picture whenever the drums land: ${round(moved)}"),
            )
        }
        println("the same loop a quarter of a second late: mean difference between the two renders")
        val failures = report(rows, "mapping-late")
        assertTrue(failures.isEmpty(), "drawings that do not follow this audio:\n" + failures.joinToString("\n"))
    }

    /** Every settled frame of a run, as pixels. */
    private fun frames(drawing: Visualization, samples: FloatArray, count: Int, side: FloatArray?): List<IntArray> {
        val (width, height) = sizeOf(drawing)
        val player = SongPlayer(samples, side = side, referencePower = REFERENCE)
        val from = 120
        val out = ArrayList<IntArray>(count - from)
        RenderHarness.forEachFrameOf(
            drawing, width, height, count, VizPalette.Prism,
            source = { player.next(delta) },
        ) { bitmap, step ->
            if (step >= from) {
                val pixels = IntArray(width * height)
                bitmap.readPixels(pixels)
                out += pixels
            }
        }
        return out
    }

    /** A steady tone with a single attack and no rhythm in it at all. */
    private fun tone(seconds: Float): FloatArray {
        val rate = 48_000
        val out = FloatArray((seconds * rate).toInt())
        for (index in out.indices) {
            val time = index.toFloat() / rate
            val rise = (time / 0.01f).coerceAtMost(1f)
            out[index] = 0.35f * rise * (sin(2f * PI.toFloat() * 220f * time) + 0.5f * sin(2f * PI.toFloat() * 440f * time))
        }
        return out
    }

    /**
     * Renders every declaring drawing in parallel, the way the other rendering suites do.
     *
     * AUDIOVIZ_SURVEY names the drawings to render, comma separated, so one drawing can be checked
     * in seconds rather than the whole catalogue in minutes. A run that names drawings proves
     * nothing about the rest.
     */
    private fun eachDrawing(work: (Int, Visualization) -> Triple<String, String, List<String>>):
        List<Triple<String, String, List<String>>> {
        val catalogue = VizCatalog.create()
        val chosen = System.getenv("AUDIOVIZ_SURVEY")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
        val indices = catalogue.indices.filter { chosen == null || catalogue[it].name in chosen }
        return RenderHarness.inParallel(indices) { index ->
            val drawing = DriverProbe.drawing(index)
            if (drawing.mapping == null) null else work(index, drawing)
        }.filterNotNull()
    }

    /**
     * Prints one line a drawing and answers the failures, less the ones the survey baseline records
     * as known faults of [check] that an open issue holds (#1014).
     */
    private fun report(rows: List<Triple<String, String, List<String>>>, check: String): List<String> {
        val failures = LinkedHashMap<String, String>()
        for ((name, numbers, problems) in rows) {
            println("  ${name.padEnd(18)} $numbers" + if (problems.isEmpty()) "" else "   << ${problems.joinToString()}")
            if (problems.isNotEmpty()) failures[name] = problems.joinToString()
        }
        val left = SurveyBaseline.applyKnown(check, rows.map { it.first }, failures)
        println("$check: ${if (left.isEmpty()) "PASS" else "FAIL"}")
        return left
    }

    private fun round(value: Float): String = ((value * 1000).roundToInt() / 1000f).toString().padStart(6)

    internal companion object {
        /** How much lower the quiet reading is, as a share of the loud one. */
        internal fun fall(loud: Float, quiet: Float): Float = if (loud <= 1e-6f) 0f else (loud - quiet) / loud

        internal fun luma(pixel: Int): Float =
            0.2126f * (pixel shr 16 and 0xFF) / 255f + 0.7152f * (pixel shr 8 and 0xFF) / 255f +
                0.0722f * (pixel and 0xFF) / 255f

        internal fun meanLuma(pixels: IntArray): Float {
            var sum = 0f
            for (pixel in pixels) sum += luma(pixel)
            return sum / pixels.size
        }

        /** The share of pixels above a dark floor: ink on a dark background. */
        internal fun ink(pixels: IntArray): Float {
            var count = 0
            for (pixel in pixels) if (luma(pixel) > 0.12f) count++
            return count.toFloat() / pixels.size
        }

        internal fun difference(a: IntArray, b: IntArray): Float {
            var sum = 0f
            for (index in a.indices) sum += abs(luma(a[index]) - luma(b[index]))
            return sum / a.size
        }

        /**
         * How long each fixture runs.
         *
         * The player hears three seconds before the first frame and a run draws six seconds, so a
         * shorter fixture ends inside the run. The picture then answers the music stopping, which
         * reads as a beat the music does not have.
         */
        const val SECONDS = 12f

        /**
         * The reference a song map would fix, so both levels are drawn on the same scale.
         *
         * It is the drum fixture's own programme power, which is what a song map measures. A
         * reference far below it puts the loud run above the top of the height curve, where it
         * clips: the loud and the quiet run then read almost the same and the test measures the
         * curve rather than the drawing.
         */
        const val REFERENCE = 0.046

        /** A music render below this is a frozen picture, whatever its silence share says. */
        const val MINIMUM_MUSIC = 0.004f

        /** How much lower a 12 dB quieter passage must read. *Judgement.* */
        const val LOUDER = 0.1f

        /**
         * The drawings that print dark ink on light paper. The loud check reads their ink against
         * their own paper (#1052). Silk prints its dyed cloth on ivory (#1058). Bars printed too, until
         * it became light columns on a dark ground (#1896).
         */
        val PRINTS: Set<String> = setOf("Silk")

        /** Spikes allowed after the attack of a held tone: the attack itself and one settling frame. */
        const val MOST_SPIKES = 2

        /** How far apart the same music, a quarter of a second late, must draw. *Judgement.* */
        const val SHIFTED = 0.004f
    }
}

/**
 * Ink measured against a print's own paper, for drawings that print dark ink on light paper (#1052).
 *
 * The global ink share counts every pixel above a dark floor, so on light paper every paper pixel
 * is ink and louder music, which adds dark ink, reads as less. Here each frame's paper is its 90th
 * luma percentile, and the ink level is the 2nd percentile of both runs together. A pixel is
 * `sat((paper - luma) / max(0.12, paper - ink level))` ink. Paper taken per frame means a
 * background that changes alone moves no ink.
 */
internal object PrintInk {
    private const val BINS = 256

    /** The frame's luma, counted into 256 bins. */
    fun histogram(pixels: IntArray): IntArray {
        val bins = IntArray(BINS)
        for (pixel in pixels) bins[(MappingQualificationTest.luma(pixel) * (BINS - 1) + 0.5f).toInt().coerceIn(0, BINS - 1)]++
        return bins
    }

    /** The luma that a share [q] of the counted pixels are at or below. */
    fun percentile(bins: IntArray, q: Float): Float {
        val total = bins.sum()
        if (total == 0) return 0f
        val wanted = q * total
        var seen = 0
        for (bin in bins.indices) {
            seen += bins[bin]
            if (seen >= wanted) return bin / (BINS - 1f)
        }
        return 1f
    }

    /** The darkest ink of all these frames together: their 2nd luma percentile. */
    fun inkLevel(frames: List<IntArray>): Float {
        val pooled = IntArray(BINS)
        for (frame in frames) for (bin in 0 until BINS) pooled[bin] += frame[bin]
        return percentile(pooled, 0.02f)
    }

    /** The mean paper-relative ink of these frames, from 0 (bare paper) to 1 (all ink). */
    fun ink(frames: List<IntArray>, inkLevel: Float): Float {
        if (frames.isEmpty()) return 0f
        var sum = 0f
        for (frame in frames) {
            val paper = percentile(frame, 0.9f)
            val range = maxOf(0.12f, paper - inkLevel)
            var weighted = 0f
            var total = 0
            for (bin in 0 until BINS) {
                val count = frame[bin]
                if (count == 0) continue
                weighted += count * ((paper - bin / (BINS - 1f)) / range).coerceIn(0f, 1f)
                total += count
            }
            sum += weighted / total
        }
        return sum / frames.size
    }
}

/**
 * Control frames for the paper-relative ink of a print (#1052). Each control is a pair of runs,
 * one for loud music and one for quiet, built by hand. A blank page, a full field, a static poster
 * and a background that changes alone must each fail a gate. A print whose ink grows with the
 * music must pass, which the global measure got wrong.
 */
class PrintInkTest {

    private val width = 128
    private val height = 80
    private val frames = 60

    /** The gates a print's loud and quiet runs fail: "loud" for too small a fall, "moves" for a still picture. */
    private class Reading(val oldFall: Float, val newFall: Float, val change: Float) {
        val failed: List<String> get() = buildList {
            if (newFall < MappingQualificationTest.LOUDER) add("loud")
            if (change < MappingQualificationTest.MINIMUM_MUSIC) add("moves")
        }
    }

    private fun read(name: String, loud: List<IntArray>, quiet: List<IntArray>): Reading {
        val loudBins = loud.map(PrintInk::histogram)
        val quietBins = quiet.map(PrintInk::histogram)
        val level = PrintInk.inkLevel(loudBins + quietBins)
        val newFall = MappingQualificationTest.fall(PrintInk.ink(loudBins, level), PrintInk.ink(quietBins, level))
        val oldFall = maxOf(
            MappingQualificationTest.fall(loud.map(MappingQualificationTest::meanLuma).average().toFloat(), quiet.map(MappingQualificationTest::meanLuma).average().toFloat()),
            MappingQualificationTest.fall(loud.map(MappingQualificationTest::ink).average().toFloat(), quiet.map(MappingQualificationTest::ink).average().toFloat()),
        )
        var change = 0f
        for (i in 1 until loud.size) change += MappingQualificationTest.difference(loud[i - 1], loud[i])
        change /= (loud.size - 1).coerceAtLeast(1)
        val reading = Reading(oldFall, newFall, change)
        println("  ${name.padEnd(28)} old fall ${"%.3f".format(oldFall)}  new fall ${"%.3f".format(newFall)}  change ${"%.4f".format(change)}  fails ${reading.failed}")
        return reading
    }

    private fun grey(level: Float): Int {
        val v = (level * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }

    /** A frame of [paper] with ink columns covering [share] of the width, the columns shifted by [phase]. */
    private fun print(paper: Float, ink: Float, share: Float, phase: Int): IntArray {
        val out = IntArray(width * height)
        val paperPixel = grey(paper)
        val inkPixel = grey(ink)
        for (y in 0 until height) for (x in 0 until width) {
            val column = (x + phase) % 16
            out[y * width + x] = if (column < share * 16f && y > height / 4) inkPixel else paperPixel
        }
        return out
    }

    private fun run(frame: (Int) -> IntArray): List<IntArray> = List(frames) { frame(it) }

    @Test
    fun aBlankPageFailsAGate() {
        val page = run { print(0.85f, 0.08f, 0f, 0) }
        assertTrue(read("blank page", page, page).failed.isNotEmpty())
    }

    @Test
    fun aConstantFullFieldFailsAGate() {
        val field = run { print(0.85f, 0.08f, 1f, 0) }
        assertTrue(read("constant full field", field, field).failed.isNotEmpty())
    }

    @Test
    fun aPerfectStaticPosterFailsAGate() {
        val poster = run { print(0.85f, 0.08f, 0.5f, 3) }
        assertTrue(read("perfect static poster", poster, poster).failed.isNotEmpty())
    }

    @Test
    fun aBackgroundThatChangesAloneFailsAGate() {
        // The same ink poster on paper that swings far in the loud run and a little in the quiet one.
        val loud = run { print(if (it % 2 == 0) 0.92f else 0.55f, 0.08f, 0.4f, 3) }
        val quiet = run { print(if (it % 2 == 0) 0.92f else 0.82f, 0.08f, 0.4f, 3) }
        val reading = read("background changes alone", loud, quiet)
        assertTrue(reading.failed.isNotEmpty())
    }

    @Test
    fun inkThatGrowsWithTheMusicPassesOnlyThePaperMeasure() {
        // Steady paper, more moving ink when loud. The global measure reads it as quieter.
        val loud = run { print(0.85f, 0.08f, 0.45f + 0.1f * (it % 3) / 2f, it) }
        val quiet = run { print(0.85f, 0.08f, 0.15f, it) }
        val reading = read("ink grows with the music", loud, quiet)
        assertTrue(reading.failed.isEmpty(), "a print whose ink follows the music must pass: ${reading.failed}")
        assertTrue(reading.oldFall < MappingQualificationTest.LOUDER, "the global measure was expected to fail this print")
    }
}
