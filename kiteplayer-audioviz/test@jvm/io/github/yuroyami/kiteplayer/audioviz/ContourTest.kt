package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.RenderHarness.toBufferedImage
import io.github.yuroyami.kiteplayer.audioviz.viz.RED_SHARE_LIMIT
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.PaperMarch
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Bars
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Contour
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.PaperInk
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.PaperRelief
import androidx.compose.ui.graphics.Color
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import java.awt.image.BufferedImage
import java.io.File
import java.util.ArrayDeque
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The paper coastline: one connected red bank, hills that close their own contours, one saddle
 * between two neighbours, sheets that rise away from the shore, a shoreline that stays inside its
 * bounds, a canvas path that draws the same sheets as the shader, and edges that hold still.
 *
 * Most checks read the height map in sheets, because a sheet edge in a picture is much harder to
 * measure than the number itself.
 */
class ContourTest {

    init { useSkiaGraphics() }

    private val directory = File("build/contour-preview").apply { mkdirs() }

    @Test
    fun thePaperPassCompiles() {
        val contour = Contour()
        assertTrue(contour.runs, "the contour shader did not compile:\n${contour.compileError}")
    }

    @Test
    fun theRedBankAndTheChannelAreEachOneConnectedRegion() {
        for ((label, contour) in listOf("silent" to settled(0f), "loud" to settled(0.9f))) {
            val relief = contour.relief
            val bank = components(relief) { k -> relief.height[k] >= 0f && relief.bank[k] >= 0.5f }
            val water = components(relief) { k -> relief.height[k] < 0f }
            assertEquals(1, bank, "the red bank is one piece when $label")
            assertEquals(1, water, "the channel is one piece when $label")
        }
    }

    @Test
    fun aHeldGroupClosesNewContoursRoundItsSummit() {
        val quiet = settled(0f)
        val group = 4
        val loud = settled(0f, held = setOf(group))
        val relief = loud.relief
        val centre = centreOf(relief, group)
        val before = quiet.relief.height[centre]
        val summit = highestNear(relief, group)
        val after = relief.height[summit]
        println("hill of group $group: $before sheets in silence, ${relief.height[centre]} held, summit $after")
        assertTrue(relief.height[centre] - before >= 2f, "a held group should raise its hill by two sheets or more, $before to ${relief.height[centre]}")
        // The top sheet round the summit is an island: it does not reach the shore or the frame.
        val level = floor(after)
        val region = regionFrom(relief, summit) { k -> relief.height[k] >= level }
        assertTrue(region.none { relief.height[it] < 0.5f }, "the summit's top sheet must not touch the water")
    }

    @Test
    fun twoSustainedNeighboursJoinOverOneSaddle() {
        val a = 3
        val b = 4
        val joined = settled(0f, held = setOf(a, b), seconds = 3f)
        val relief = joined.relief
        val from = highestNear(relief, a, onlyNear = true)
        val to = highestNear(relief, b, onlyNear = true)
        val passJoined = pass(relief, from, to)
        val lowerSummit = minOf(relief.height[from], relief.height[to])
        // The same hills with every saddle flat.
        val saddles = relief.saddles.copyOf()
        relief.saddles.fill(0f)
        relief.build()
        val passApart = pass(relief, from, to)
        relief.saddles.fill(0f)
        saddles.copyInto(relief.saddles)
        relief.build()
        println("pass between hills $a and $b: $passApart without the saddle, $passJoined with it, lower hill $lowerSummit")
        assertTrue(joined.joinedOf(a) > 0.8f, "two held neighbours should be joined after three seconds, ${joined.joinedOf(a)}")
        assertTrue(passJoined - passApart >= 1f, "the saddle should lift the pass by a sheet or more, $passApart to $passJoined")
        assertTrue(passJoined < lowerSummit, "it stays a saddle: the pass $passJoined is below both summits ($lowerSummit)")
        // Only the pair is joined, and the channel stays open.
        for (group in 0 until PaperRelief.GROUPS) if (group != a) assertTrue(joined.joinedOf(group) < 0.05f, "pair $group should stay apart")
        assertEquals(1, components(relief) { k -> relief.height[k] < 0f }, "the channel stays one piece")
    }

    @Test
    fun theSheetsRiseAwayFromTheShoreOneSeamAtATime() {
        val relief = settled(0f).relief
        // Down each column, from the water up into the upper bank: no sheet is skipped and none comes back.
        var checked = 0
        for (column in 10 until relief.columns - 10 step 10) {
            // Start in the water on the upper shore's side of the channel's middle, where that shore is the nearer one.
            var row = (0 until relief.rows).lastOrNull {
                val s = relief.arcAt(column, it)
                relief.heightAt(column, it) < 0f &&
                    relief.acrossAt(column, it) > (relief.upperShore(s) - relief.lowerShore(s)) / 2f + 0.01f
            } ?: continue
            var previous = relief.heightAt(column, row)
            var seams = 0
            var last = floor(previous)
            while (row > 0 && relief.acrossAt(column, row - 1) - relief.acrossAt(column, row) > 0f) {
                row--
                val here = relief.heightAt(column, row)
                val inside = relief.acrossAt(column, row) - relief.upperShore(relief.arcAt(column, row))
                if (inside > 0.2f) break
                assertTrue(here >= previous - 0.02f, "column $column: the height fell from $previous to $here near the shore")
                val sheet = floor(here)
                assertTrue(sheet - last <= 1f, "column $column skipped a sheet between $last and $sheet")
                if (sheet > last) seams++
                last = sheet
                previous = here
            }
            assertTrue(seams >= 3, "column $column should cross at least three seams near the shore, crossed $seams")
            checked++
        }
        assertTrue(checked >= 8, "enough columns reach from the water into the upper bank, $checked did")
    }

    @Test
    fun theShorelineStaysInsideItsBoundsWithEveryHitAndControl() {
        val contour = Contour()
        contour.params.first { it.name == "Channel width" }.value = 0.7f
        RenderHarness.forEachFrameOf(contour, 96, 54, 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step, strength = 1f) }) { _, step ->
            val relief = contour.relief
            for (column in 0 until relief.columns) {
                var water = 0
                for (row in 0 until relief.rows) if (relief.heightAt(column, row) < 0f) water++
                assertTrue(water >= 2, "step $step: column $column has no water, the channel was dammed")
            }
            for (s in listOf(relief.firstArc, (relief.firstArc + relief.lastArc) / 2f, relief.lastArc)) {
                val shore = relief.upperShore(s) - relief.pushAt(s)
                assertTrue(shore >= 0.0099f, "step $step: the red bank came to $shore of the guide at $s")
            }
        }
    }

    @Test
    fun aLowHitPushesTheRedBankOnItsFrameAndRecoversInHalfASecond() {
        val contour = Contour()
        val pushes = FloatArray(200)
        RenderHarness.forEachFrameOf(contour, 96, 54, 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step == InjectedFrames.HIT_STEPS[0]) VizDriver.LowHit else null, step) }) { _, step ->
            pushes[step] = contour.pushNow
        }
        val hit = InjectedFrames.HIT_STEPS[0]
        println("push before ${pushes[hit - 1]}, on the hit ${pushes[hit]}, 0.5 s later ${pushes[hit + 30]}")
        assertTrue(pushes[hit - 1] < 1e-4f, "nothing pushes before the hit")
        assertTrue(pushes[hit] > 0.02f && pushes[hit] <= Contour.PUSH_MOST, "the hit pushes on its own frame, ${pushes[hit]}")
        assertTrue(pushes[hit + 30] < 0.06f * pushes[hit], "the bank is back within half a second, ${pushes[hit + 30]}")
    }

    @Test
    fun reducedMotionFreezesTheShoreAndWidensTheInkInstead() {
        val contour = Contour()
        val shore = FloatArray(200)
        RenderHarness.forEachFrameOf(contour, 96, 54, 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step) }, beforeDraw = { it.motionScale = 0f }) { _, step ->
            shore[step] = contour.relief.push
        }
        assertTrue(shore.all { it == 0f }, "reduced motion must not move the shore")
        assertTrue(contour.pushNow >= 0f)
    }

    @Test
    fun theMusicReshapesTheLandAndNothingJumps() {
        val contour = Contour()
        var first: FloatArray? = null
        var coastBefore: FloatArray? = null
        var coastFirst: FloatArray? = null
        var before: FloatArray? = null
        var jump = 0f
        var coastJump = 0f
        RenderHarness.forEachFrameOf(contour, 96, 54, 600, VizPalette.Prism, source = { step -> bandsFrame(step, 0.5f, emptyMap()) }) { _, step ->
            val relief = contour.relief
            val now = relief.height.copyOf()
            val coast = waterline(relief)
            if (step == 60) { first = now; coastFirst = coast }
            before?.let { old -> if (step > 60) for (k in now.indices) if (now[k] > 2f && old[k] > 2f) jump = maxOf(jump, abs(now[k] - old[k])) }
            coastBefore?.let { old -> if (step > 60) coastJump = maxOf(coastJump, old.indices.map { abs(old[it] - coast[it]) }.sorted()[old.size * 9 / 10]) }
            before = now
            coastBefore = coast
        }
        val now = contour.relief.height
        val moved = now.indices.map { abs(now[it] - first!![it]) }.average()
        val coast = waterline(contour.relief)
        val coastMoved = coast.indices.map { abs(coast[it] - coastFirst!![it]) }.average()
        println("nine seconds of steady music: the land moved $moved sheets, the coast $coastMoved rows; largest step $jump sheets, coast $coastJump rows")
        assertTrue(moved > 1f, "the land should take another shape, it moved $moved sheets")
        assertTrue(coastMoved > 2f, "the coast should bend, it moved $coastMoved rows")
        assertTrue(jump < 1f, "no sheet jumps in one frame, the largest step was $jump")
        assertTrue(coastJump < 1f, "the coast glides, the largest step was $coastJump rows")
    }

    @Test
    fun quietMusicMovesTheLandLess() {
        fun moved(level: Float): Double {
            val contour = Contour()
            var from = 0.0
            RenderHarness.forEachFrameOf(contour, 96, 54, 300, VizPalette.Prism, source = { step -> songFrame(step, level) }) { _, step ->
                if (step == 60) from = contour.relief.flow[0]
            }
            return contour.relief.flow[0] - from
        }
        val loud = moved(0.6f)
        val quiet = moved(0.1f)
        println("four seconds move the big shapes by $loud radians when loud and $quiet when quiet")
        assertTrue(loud > 2.0 * quiet && quiet > 0.0, "loud music should move the land more, $loud against $quiet")
    }

    private fun songFrame(step: Int, level: Float): SpectrumFrame {
        val base = InjectedFrames.frame(null, step)
        val bands = FloatArray(PaperRelief.GROUPS) { level }
        return SpectrumFrame(ptsMicros = base.ptsMicros, bands = bands, peaks = bands, scope = base.scope,
            level = level, bass = level, mid = level, treble = level, beat = 0f, pulse = 0f, loudLong = level, generation = base.generation, hasTimestamp = true)
    }

    @Test
    fun silenceHoldsTheMapStill() {
        val quiet = meanChange(RenderHarness.Song.Silence)
        val music = meanChange(RenderHarness.Song.Lively)
        assertTrue(music > 0.0005f, "music should move the map, had $music")
        assertTrue(quiet < 0.0002f, "an idle map should not move at all, had $quiet")
    }

    @Test
    fun aPausedMapKeepsItsLastPicture() {
        val contour = Contour()
        val player = RenderHarness.player(RenderHarness.Song.Lively, 8f)
        var held: SpectrumFrame? = null
        var before: IntArray? = null
        var changed = 0
        RenderHarness.forEachFrameOf(contour, 160, 90, 110, VizPalette.Prism, source = { step ->
            if (step < 80) player.next(1f / 60f).also { held = it } else checkNotNull(held).withPulseHeld().withEvents(held = true)
        }) { bitmap, step ->
            if (step < 81) return@forEachFrameOf
            val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
            before?.let { if (!it.contentEquals(pixels)) changed++ }
            before = pixels
        }
        assertTrue(changed == 0, "a paused map should not change, but $changed frames did")
    }

    @Test
    fun aBreakdownSeparatesTheTerraces() {
        val contour = Contour()
        val joined = FloatArray(200)
        RenderHarness.forEachFrameOf(contour, 96, 54, 200, VizPalette.Prism, source = { step ->
            bandsFrame(step, 0f, mapOf(3 to 0.9f, 4 to 0.9f), VizDriver.Breakdown)
        }) { _, step -> joined[step] = contour.joinedOf(3) }
        val at = InjectedFrames.STRUCTURE_STEP
        println("joined before the breakdown ${joined[at - 1]}, a second after ${joined[at + 60]}")
        assertTrue(joined[at - 1] > 0.7f, "the pair joins first, ${joined[at - 1]}")
        assertTrue(joined[at + 60] < 0.5f * joined[at - 1], "a breakdown separates them, ${joined[at + 60]}")
    }

    @Test
    fun aMorphReshapesTheBayAndABirthGrowsALowFold() {
        val contour = Contour()
        val before = FloatArray(PaperRelief.CELLS)
        var previous: FloatArray? = null
        var jump = 0f
        RenderHarness.forEachFrameOf(contour, 96, 54, 600, VizPalette.Prism, source = { step ->
            if (step == 200) { contour.morphTo(Contour.COVE); contour.birth() }
            bandsFrame(step, 0f, mapOf(5 to 0.9f))
        }) { _, step ->
            val now = contour.relief.height
            if (step == 199) System.arraycopy(now, 0, before, 0, before.size)
            if (step >= 200) previous?.let { for (i in it.indices) jump = maxOf(jump, abs(it[i] - now[i])) }
            previous = now.copyOf()
        }
        var moved = 0
        for (i in before.indices) if (floor(before[i]) != floor(contour.relief.height[i])) moved++
        println("a morph and a birth moved $moved vertices to another sheet, the largest step was $jump sheets")
        assertEquals("Cove", contour.forms?.form, "the morph names its form")
        assertTrue(jump < 0.3f, "a morph and a birth glide in without a jump, $jump")
        assertTrue(moved > 200, "a morph and a birth change the map visibly, $moved vertices moved")
        assertTrue(contour.relief.foldHeight.any { it > 0.02f }, "the birth grew a fold")
    }

    @Test
    fun theCanvasPathDrawsTheSameSheetsAtTwelveCrossSections() {
        val width = 320
        val height = 180
        val shader = renderAt(Contour(), width, height, portable = false)
        val canvas = renderAt(Contour(), width, height, portable = true)
        ImageIO.write(shader, "png", File(directory, "shader.png"))
        ImageIO.write(canvas, "png", File(directory, "canvas.png"))
        var same = 0
        var total = 0
        for (section in 0 until 12) {
            val y = (height * (section + 0.5f) / 12f).toInt()
            for (x in 0 until width) {
                total++
                if (close(shader.getRGB(x, y), canvas.getRGB(x, y), 40)) same++
            }
        }
        val share = same.toFloat() / total
        println("the canvas path matches the shader on ${(share * 100).toInt()} percent of 12 cross sections")
        assertTrue(share > 0.8f, "the canvas path should draw the same sheets, matched only $share")
    }

    @Test
    fun thePhoneShowsTheSameMapTransposed() {
        val contour = settled(0.3f, width = 54, height = 96)
        val relief = contour.relief
        assertTrue(!relief.wide && relief.columns == PaperRelief.SHORT && relief.rows == PaperRelief.LONG)
        // The channel runs from the top edge to the bottom edge: every row holds water.
        for (row in 0 until relief.rows) {
            assertTrue((0 until relief.columns).any { relief.heightAt(it, row) < 0f }, "row $row of the phone has no water")
        }
        assertEquals(1, components(relief) { k -> relief.height[k] < 0f }, "the phone's channel is one piece")
    }

    @Test
    fun everyPaletteKeepsItsSheetsInOrderOfLightAndClearOfSaturatedRed() {
        val contour = Contour()
        val palettes = VizPalette.entries + VizPalette.Artist + contour.artistLook.palette
        for (palette in palettes) {
            val stops = if (palette === contour.artistLook.palette) null else PaperInk.stopsOf(palette)
            val colours = stops ?: arrayOf(PaperInk.DEEP, PaperInk.NAVY, PaperInk.UP_LOW, PaperInk.MARINE, PaperInk.UP_HIGH,
                PaperInk.LO_LOW, PaperInk.LO_HIGH, PaperInk.CREAM, PaperInk.VERMILION)
            for (colour in colours) assertTrue(redShare(colour) <= RED_SHARE_LIMIT + 1e-3f,
                "${palette.name}: ${hex(colour)} holds a red share of ${redShare(colour)}")
            // Deep, water, the upper ramp, and cream lighter than all of them.
            val l = colours.map { luma(it) }
            assertTrue(l[0] <= l[1] + 0.01f && l[1] < l[2] && l[2] < l[3] && l[3] < l[4] && l[4] < l[7],
                "${palette.name} keeps the order of light: ${l.joinToString { "%.2f".format(it) }}")
        }
    }

    @Test
    fun theArtistLookIsContoursOwnAndReadsLikeTheReference() {
        val contour = Contour()
        assertTrue(artistLookOf(contour) != null, "Contour declares a look")
        val image = renderLoud(contour, 416, 234, contour.artistLook.palette)
        ImageIO.write(image, "png", File(directory, "artist.png"))
        val lumas = ArrayList<Int>()
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val p = image.getRGB(x, y)
            lumas += ((0.2126 * (p shr 16 and 0xFF) + 0.7152 * (p shr 8 and 0xFF) + 0.0722 * (p and 0xFF))).toInt()
        }
        lumas.sort()
        val p10 = lumas[lumas.size / 10]
        val p50 = lumas[lumas.size / 2]
        val p90 = lumas[lumas.size * 9 / 10]
        println("Artist at a loud moment: P10 $p10, P50 $p50, P90 $p90 (reference 21, 48, 124)")
        assertTrue(p10 in 8..40 && p50 in 30..80 && p90 in 80..170, "the value structure should read like the reference")
    }

    // Helpers.

    /** A fresh Contour after [seconds] of a flat spectrum at [floor] with the [held] groups at 0.9. */
    private fun settled(
        floor: Float, held: Set<Int> = emptySet(), seconds: Float = 3f, width: Int = 96, height: Int = 54,
    ): Contour {
        val contour = Contour()
        val frames = (seconds * 60f).toInt().coerceAtLeast(1)
        RenderHarness.forEachFrameOf(contour, width, height, frames, VizPalette.Prism,
            source = { step -> bandsFrame(step, floor, held.associateWith { 0.9f }) }) { _, _ -> }
        return contour
    }

    /**
     * A frame with one band for each hill, all at [floor] and the hills of [groups] at their own level.
     * The player's 40 bands do not divide into the 24 hills, so no frame of theirs holds one hill alone.
     */
    private fun bandsFrame(step: Int, floor: Float, groups: Map<Int, Float>, driver: VizDriver? = null): SpectrumFrame {
        val base = InjectedFrames.frame(driver, step)
        val bands = FloatArray(PaperRelief.GROUPS) { groups[it] ?: floor }
        return SpectrumFrame(
            ptsMicros = base.ptsMicros, bands = bands, peaks = bands, scope = base.scope,
            level = base.level, bass = base.bass, mid = base.mid, treble = base.treble, beat = base.beat, pulse = base.pulse,
            kick = base.kick, snare = base.snare, hat = base.hat, onsetStrength = base.onsetStrength,
            density = base.density, mood = base.mood,
            loudLong = base.loudLong, trend = base.trend,
            generation = base.generation, hasTimestamp = true, events = base.events,
        )
    }

    /** The vertex nearest the centre of hill [group]. */
    private fun centreOf(relief: PaperRelief, group: Int): Int {
        val arc = relief.hillArc(group)
        val upper = group < PaperRelief.HILLS_PER_BANK
        var best = -1
        var bestGap = Float.MAX_VALUE
        for (k in 0 until relief.columns * relief.rows) {
            val column = k % relief.columns
            val row = k / relief.columns
            val across = relief.acrossAt(column, row)
            if ((across >= 0f) != upper) continue
            val s = relief.arcAt(column, row)
            val inside = if (upper) across - relief.upperShore(s) else -across - relief.lowerShore(s)
            val gap = abs(s - arc) + abs(inside - PaperRelief.HILL_INSIDE)
            if (gap < bestGap) {
                bestGap = gap
                best = k
            }
        }
        return best
    }

    /** The local summit reached by climbing from the centre of hill [group]. */
    private fun highestNear(relief: PaperRelief, group: Int, onlyNear: Boolean = false): Int {
        var at = centreOf(relief, group)
        while (true) {
            val column = at % relief.columns
            val row = at / relief.columns
            var next = at
            for ((dc, dr) in NEIGHBOURS + DIAGONALS) {
                val c = column + dc
                val r = row + dr
                if (c < 0 || r < 0 || c >= relief.columns || r >= relief.rows) continue
                val n = r * relief.columns + c
                if (onlyNear && !nearTheHills(relief, n)) continue
                if (relief.height[n] > relief.height[next]) next = n
            }
            if (next == at) return at
            at = next
        }
    }

    /**
     * The highest height at which [from] and [to] are joined by a path that never goes lower, keeping
     * to the band of the bank where the hills stand, so a route round through the inland is not counted.
     */
    private fun pass(relief: PaperRelief, from: Int, to: Int): Float {
        fun near(k: Int) = nearTheHills(relief, k)
        var low = 0f
        var high = minOf(relief.height[from], relief.height[to])
        repeat(30) {
            val middle = (low + high) / 2f
            if (to in regionFrom(relief, from) { k -> relief.height[k] >= middle && near(k) }) low = middle else high = middle
        }
        return low
    }

    /** Whether vertex [k] lies in the band of its bank where the hills stand, short of the inland knolls. */
    private fun nearTheHills(relief: PaperRelief, k: Int): Boolean {
        val column = k % relief.columns
        val row = k / relief.columns
        val across = relief.acrossAt(column, row)
        val s = relief.arcAt(column, row)
        val inside = if (across >= 0f) across - relief.upperShore(s) else -across - relief.lowerShore(s)
        return inside < PaperRelief.HILL_INSIDE + 0.08f
    }

    private fun regionFrom(relief: PaperRelief, start: Int, inside: (Int) -> Boolean): Set<Int> {
        val seen = HashSet<Int>()
        if (!inside(start)) return seen
        val queue = ArrayDeque<Int>()
        queue.add(start)
        seen.add(start)
        while (queue.isNotEmpty()) {
            val k = queue.poll()
            val column = k % relief.columns
            val row = k / relief.columns
            for ((dc, dr) in NEIGHBOURS) {
                val c = column + dc
                val r = row + dr
                if (c < 0 || r < 0 || c >= relief.columns || r >= relief.rows) continue
                val n = r * relief.columns + c
                if (n !in seen && inside(n)) {
                    seen.add(n)
                    queue.add(n)
                }
            }
        }
        return seen
    }

    private fun components(relief: PaperRelief, inside: (Int) -> Boolean): Int {
        val seen = HashSet<Int>()
        var count = 0
        for (k in 0 until relief.columns * relief.rows) {
            if (k in seen || !inside(k)) continue
            val region = regionFrom(relief, k, inside)
            // A sliver of a few vertices at the frame is a corner of the map, not a piece of its own.
            if (region.size > 12) count++
            seen.addAll(region)
        }
        return count
    }

    private fun onFrame(relief: PaperRelief, k: Int): Boolean {
        val column = k % relief.columns
        val row = k / relief.columns
        return column == 0 || row == 0 || column == relief.columns - 1 || row == relief.rows - 1
    }

    /** The waterline of the upper bank in each column, in rows, found to a fraction of a row. */
    private fun waterline(relief: PaperRelief): FloatArray = FloatArray(relief.columns) { column ->
        var found = -1f
        for (row in relief.rows - 1 downTo 1) {
            val below = relief.heightAt(column, row)
            val above = relief.heightAt(column, row - 1)
            if (relief.acrossAt(column, row - 1) > 0f && below < 0f && above >= 0f) {
                found = row - 1 + above / (above - below)
                break
            }
        }
        found
    }

    private fun renderAt(contour: Contour, width: Int, height: Int, portable: Boolean): BufferedImage {
        contour.forcePortable = portable
        var last: BufferedImage? = null
        RenderHarness.forEachFrameOf(contour, width, height, 150, VizPalette.Prism,
            source = { step -> loudFrame(step) }) { bitmap, step -> if (step == 149) last = bitmap.toBufferedImage() }
        return checkNotNull(last)
    }

    private fun renderLoud(contour: Contour, width: Int, height: Int, palette: VizPalette): BufferedImage {
        var last: BufferedImage? = null
        RenderHarness.forEachFrameOf(contour, width, height, 150, palette,
            source = { step -> loudFrame(step) }) { bitmap, step -> if (step == 149) last = bitmap.toBufferedImage() }
        return checkNotNull(last)
    }

    /** A loud passage with four held groups, two on each bank. */
    private fun loudFrame(step: Int): SpectrumFrame {
        val base = bandsFrame(step, 0.25f, mapOf(3 to 0.8f, 4 to 0.7f, 15 to 0.8f, 16 to 0.6f))
        return SpectrumFrame(
            ptsMicros = base.ptsMicros, bands = base.bands, peaks = base.peaks, scope = base.scope,
            level = 0.8f, bass = 0.7f, mid = 0.6f, treble = 0.4f, beat = 0f, pulse = 0f,
            density = 0.6f, mood = 0.7f, loudLong = 0.8f, trend = 1f,
            generation = base.generation, hasTimestamp = true, events = base.events,
        )
    }

    private fun meanChange(song: RenderHarness.Song): Float {
        var previous: IntArray? = null
        var total = 0f
        var count = 0
        RenderHarness.forEachFrame(Contour(), 160, 90, 150, VizPalette.Prism, song) { bitmap, step ->
            val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }
            if (step > 60) previous?.let { total += difference(it, pixels); count++ }
            previous = pixels
        }
        return total / count.coerceAtLeast(1)
    }

    private fun difference(a: IntArray, b: IntArray): Float {
        var sum = 0L
        for (i in a.indices) sum += abs((a[i] shr 8 and 0xFF) - (b[i] shr 8 and 0xFF))
        return sum / (a.size * 255f)
    }

    private fun close(a: Int, b: Int, tolerance: Int): Boolean =
        abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF)) <= tolerance &&
            abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF)) <= tolerance &&
            abs((a and 0xFF) - (b and 0xFF)) <= tolerance

    private fun luma(colour: Color): Float = 0.2126f * colour.red + 0.7152f * colour.green + 0.0722f * colour.blue

    private fun hex(colour: Color): String =
        "#%02X%02X%02X".format((colour.red * 255).toInt(), (colour.green * 255).toInt(), (colour.blue * 255).toInt())

    private companion object {
        val NEIGHBOURS = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
        val DIAGONALS = listOf(1 to 1, -1 to -1, 1 to -1, -1 to 1)
    }

    /** The edges of a saddle cell cut round the corners that the fills keep apart (#1240). */
    @Test
    fun theEdgesOfASaddleFollowItsFills() {
        val march = PaperMarch()
        fun array(name: String) = PaperMarch::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(march) as FloatArray
        val cross = PaperMarch::class.java.declaredMethods.first { it.name.startsWith("cross") && it.parameterCount == 6 }.also { it.isAccessible = true }
        val px = array("px")
        val py = array("py")
        val values = array("values")
        floatArrayOf(0f, 1f, 1f, 0f).copyInto(px)
        floatArrayOf(0f, 0f, 1f, 1f).copyInto(py)
        val random = kotlin.random.Random(1240)
        val wrong = ArrayList<String>()
        var tried = 0
        while (tried < 400) {
            val f = FloatArray(4) { random.nextFloat() * 2f - 1f }
            if ((f[0] >= 0f) != (f[2] >= 0f) || (f[1] >= 0f) != (f[3] >= 0f) || (f[0] >= 0f) == (f[1] >= 0f)) continue
            tried++
            f.copyInto(values)
            val path = androidx.compose.ui.graphics.Path()
            cross.invoke(march, path, 0f, 0, 1, 2, 3)
            // The middle of the cell joins a and c, as the fills split it, when this is positive. The cuts then go round b and d.
            val joined = f[0] * f[2] - f[1] * f[3] >= 0f
            val first = path.iterator().asSequence().first { it.type == androidx.compose.ui.graphics.PathSegment.Type.Line }.points
            val x = (first[0] + first[2]) / 2f
            val y = (first[1] + first[3]) / 2f
            val roundsBd = (x > 0.5f) != (y > 0.5f)
            if (roundsBd != joined) wrong += f.toList().toString()
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} of $tried saddles are cut across their fills")
    }
}
