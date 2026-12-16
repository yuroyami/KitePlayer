package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.BendProjection
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.HoopHistory
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.Pipe
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pipe: a dark ceramic tunnel that bends out of sight, where each hit becomes a hoop of light that
 * travels toward the viewer over a fixed span of heard time (#1067).
 */
class PipeTest {

    init { useSkiaGraphics() }

    @Test
    fun theInverseProjectionFindsEveryRingAgain() {
        val projection = BendProjection()
        val point = FloatArray(2)
        var worst = 0f
        for ((width, height) in listOf(416f to 234f, 216f to 384f)) {
            projection.layout(width, height)
            for (pose in Pipe.POSES) {
                projection.roll = pose[2]
                projection.bend(pose[0], pose[1])
                for (r in listOf(0.08f, 0.2f, 0.5f, 1f, 1.8f)) for (k in 0 until 24) {
                    val theta = k * 0.2618f - 3.1f
                    projection.toView(r, theta, point)
                    val back = projection.radiusAt(point[0], point[1])
                    // The error in pixels of the view across the ring.
                    worst = max(worst, abs(back - r) * projection.pixelsPerRadius(theta))
                    val q = FloatArray(2).also { projection.toBend(point[0], point[1], it) }
                    val angle = projection.angleOf(q[0], q[1], back)
                    assertTrue(BendProjection.angleBetween(angle, theta) < 1e-3f, "angle $angle against $theta at radius $r")
                }
            }
        }
        println("pipe: the inverse projection misses by at most $worst px")
        assertTrue(worst < 0.01f, "the inverse projection misses by $worst px")
    }

    @Test
    fun everyRingHoldsTheSmallerOnesThroughEveryBend() {
        val projection = BendProjection()
        projection.layout(416f, 234f)
        val point = FloatArray(2)
        // The longest bend allowed, at every angle, and the default poses.
        val bends = Pipe.POSES.map { it[0] to it[1] } + (0 until 8).map { 0.9f * cos(it * 0.785f) to 0.9f * sin(it * 0.785f) }
        for ((bx, by) in bends) {
            projection.bend(bx, by)
            val length = kotlin.math.hypot(projection.bendX, projection.bendY)
            assertTrue(length <= BendProjection.MAX_BEND + 1e-5f, "the bend is held under its longest, had $length")
            for (r in listOf(0.1f, 0.3f, 0.9f)) for (k in 0 until 64) {
                // A point on the larger ring lies outside the smaller one: its radius is larger.
                projection.toView(r * 1.05f, k * 0.0982f, point)
                val at = projection.radiusAt(point[0], point[1])
                assertTrue(at > r, "the ring of ${r * 1.05f} crosses the ring of $r at angle ${k * 0.0982f}")
            }
        }
    }

    @Test
    fun theAgeOfARadiusIsTheInverseOfTheRadiusOfAnAge() {
        for (step in 0..68) {
            val age = step * 0.05f
            val r = BendProjection.radiusOfAge(age)
            val back = BendProjection.ageOfRadius(r)
            assertTrue(abs(back - age) < 2e-3f, "age $age comes back as $back through radius $r")
        }
        // The hoop of a new hit starts at the far end and reaches the viewer's depth after the travel.
        assertEquals(BendProjection.K / BendProjection.Z_FAR, BendProjection.radiusOfAge(0f), 1e-5f)
        assertEquals(BendProjection.K / BendProjection.Z_NEAR, BendProjection.radiusOfAge(BendProjection.TRAVEL), 1e-3f)
    }

    @Test
    fun theLookupGivesBackTheTimeOfEveryHoop() {
        // Seven low hits with one close pair and two body hits, as in the scripted capture, and a 60 ms doublet.
        val times = floatArrayOf(-2.93f, -2.67f, -2.35f, -2.25f, -1.96f, -1.89f, -1.44f, -0.88f, -0.31f, -0.25f)
        val history = HoopHistory()
        history.advance(3f, BendProjection.LONGEST)
        for (t in times) history.add(HoopHistory.LOW, 0.8f, -t, 0.5f, 0.3f)
        history.pack()
        var worst = 0f
        for (t in times) {
            // Read the lookup at the hoop's own age, as the shader does, and recover its birth.
            val recovered = recoveredAge(history, -t)
            worst = max(worst, abs(recovered - (-t)))
            println("pipe: hoop born at $t s is read back at ${-recovered} s")
        }
        assertTrue(worst < 1e-3f, "the lookup gives a hoop's time back within a millisecond, missed by $worst s")
        // Half way between the doublet the nearer hoop owns the age, and no third hoop appears there.
        val middle = (0.31f + 0.25f) / 2f
        assertTrue(abs(recoveredAge(history, middle) - middle) > 0.025f, "no hoop between the two of a doublet")
    }

    @Test
    fun twoKickSpacingsKeepTheirSpacingInTheTunnel() {
        for (spacing in listOf(0.25f, 0.5f)) {
            val history = HoopHistory()
            history.advance(0.01f, BendProjection.LONGEST)
            history.add(HoopHistory.LOW, 1f, 0f, 0.5f, 0.3f)
            history.advance(spacing, BendProjection.LONGEST)
            history.add(HoopHistory.LOW, 1f, 0f, 0.5f, 0.3f)
            history.advance(0.7f, BendProjection.LONGEST)
            val gap = history.ageOf(0) - history.ageOf(1)
            val outer = BendProjection.radiusOfAge(history.ageOf(0))
            val inner = BendProjection.radiusOfAge(history.ageOf(1))
            println("pipe: hits $spacing s apart are $gap s apart, at radii $inner and $outer")
            assertEquals(spacing, gap, 1e-4f)
            assertTrue(outer > inner, "the older hoop is nearer the viewer")
        }
    }

    @Test
    fun aHitLandsAsAHoopAtTheFarEndAndTravelsOnHeardTime() {
        val pipe = Pipe()
        val first = InjectedFrames.HIT_STEPS.first()
        var bornAt = -1f
        var twoSeconds = -1f
        RenderHarness.forEachFrameOf(pipe, 64, 36, first + 121, VizPalette.Prism,
            source = { InjectedFrames.frame(if (it <= first) VizDriver.LowHit else null, it) }) { _, step ->
            if (step == first) bornAt = pipe.hoops.newestAge
            if (step == first + 120) twoSeconds = pipe.hoops.ageOf(0)
        }
        val far = BendProjection.radiusOfAge(bornAt)
        val later = BendProjection.radiusOfAge(twoSeconds)
        println("pipe: the hoop is $bornAt s old at radius $far on its frame, and $twoSeconds s old at radius $later two seconds on")
        assertTrue(bornAt in 0f..0.02f, "the hoop is born at the far end on the frame of its hit, age $bornAt")
        assertEquals(2f, twoSeconds, 0.02f)
        assertTrue(far < 1.05f * BendProjection.K / BendProjection.Z_FAR && later > 2f * far, "the hoop comes toward the viewer: radius $far, then $later")
    }

    @Test
    fun theShaderDrawsAHoopWhereTheProjectionPutsIt() {
        val width = 320
        val height = 180
        val first = InjectedFrames.HIT_STEPS.first()
        val at = first + 120
        fun run(driver: VizDriver?): Pair<IntArray, Pipe> {
            val pipe = Pipe()
            var pixels = IntArray(0)
            RenderHarness.forEachFrameOf(pipe, width, height, at + 1, Pipe.LOOK.palette,
                source = { InjectedFrames.frame(if (it <= first) driver else null, it) }) { bitmap, step ->
                if (step == at) pixels = IntArray(width * height).also { bitmap.readPixels(it) }
            }
            return pixels to pipe
        }
        val (still, _) = run(null)
        val (hit, pipe) = run(VizDriver.LowHit)
        val r = BendProjection.radiusOfAge(pipe.hoops.ageOf(0))
        val projection = pipe.projection
        projection.layout(width.toFloat(), height.toFloat())
        var count = 0
        var sum = 0f
        var brightest = 0f
        for (i in hit.indices) brightest = max(brightest, luma(hit[i]) - luma(still[i]))
        for (y in 0 until height) for (x in 0 until width) {
            val gain = luma(hit[y * width + x]) - luma(still[y * width + x])
            if (gain < 0.5f * brightest) continue
            val q = FloatArray(2).also { projection.toBend(x + 0.5f, y + 0.5f, it) }
            val pr = projection.radiusOf(q[0], q[1])
            sum += abs(pr - r) * projection.pixelsPerRadius(projection.angleOf(q[0], q[1], pr))
            count++
        }
        val mean = if (count == 0) 99f else sum / count
        println("pipe: $count pixels of the hoop at radius $r, $mean px from the ring on average")
        assertTrue(count > 20, "the hoop shows, $count pixels")
        assertTrue(mean < 1.5f, "the shader draws the hoop on the projection's ring, $mean px off")
    }

    @Test
    fun aLowHitLightsTheNearestRibOnItsOwnFrame() {
        val width = 160
        val height = 90
        val first = InjectedFrames.HIT_STEPS.first()
        fun run(driver: VizDriver?): Pair<IntArray, Pipe> {
            val pipe = Pipe()
            var pixels = IntArray(0)
            RenderHarness.forEachFrameOf(pipe, width, height, first + 1, Pipe.LOOK.palette,
                source = { InjectedFrames.frame(driver, it) }) { bitmap, step ->
                if (step == first) pixels = IntArray(width * height).also { bitmap.readPixels(it) }
            }
            return pixels to pipe
        }
        val (still, _) = run(null)
        val (hit, pipe) = run(VizDriver.LowHit)
        val rib = pipe.accentRib
        var lit = 0
        for (i in hit.indices) if (luma(hit[i]) - luma(still[i]) > 0.08f) lit++
        println("pipe: the low hit lights rib $rib, $lit pixels brighter on its own frame")
        assertTrue(rib >= 0 && rib == pipe.nearestVisibleRib(), "the accent is on the nearest visible rib, had $rib")
        assertTrue(lit > 30, "the rib shows the hit on the frame that delivers it, $lit pixels")
        assertTrue(lit < width * height / 8, "the accent is a line, not a flash of the wall: $lit pixels")
    }

    @Test
    fun aBodyHitAloneMakesOneCoolHoop() {
        val pipe = Pipe()
        val first = InjectedFrames.HIT_STEPS.first()
        RenderHarness.forEachFrameOf(pipe, 64, 36, first + 2, VizPalette.Prism,
            source = { InjectedFrames.frame(VizDriver.BodyHit, it) }) { _, _ -> }
        assertEquals(1, pipe.hoops.count, "one body hit, one hoop")
        assertEquals(HoopHistory.BODY, pipe.hoops.kindOf(0))
        assertEquals(-1, pipe.accentRib, "a body hit lights no rib")
    }

    @Test
    fun hitsNeverMoveTheView() {
        fun run(driver: VizDriver?): FloatArray {
            val pipe = Pipe()
            val seen = ArrayList<Float>()
            RenderHarness.forEachFrameOf(pipe, 64, 36, 400, VizPalette.Prism,
                source = { InjectedFrames.frame(driver, it) }) { _, _ ->
                seen += listOf(pipe.projection.bendX, pipe.projection.bendY, pipe.projection.roll, pipe.lipScale,
                    pipe.projection.originX, pipe.projection.originY)
            }
            return seen.toFloatArray()
        }
        val still = run(null)
        for (driver in listOf(VizDriver.LowHit, VizDriver.BodyHit, VizDriver.HighHit)) {
            assertTrue(still.contentEquals(run(driver)), "$driver moved the view")
        }
    }

    @Test
    fun hoopsLeaveOnlyOnceTheyAreOutOfTheFrame() {
        val pipe = Pipe()
        val first = InjectedFrames.HIT_STEPS.first()
        var lastAge = 0f
        var goneAt = -1
        RenderHarness.forEachFrameOf(pipe, 160, 90, first + 260, VizPalette.Prism,
            source = { InjectedFrames.frame(if (it <= first) VizDriver.LowHit else null, it) }) { _, step ->
            if (pipe.hoops.count > 0) lastAge = pipe.hoops.ageOf(0)
            else if (step > first && goneAt < 0) goneAt = step
        }
        // The frame after the last one that held it is the first without it.
        val radius = BendProjection.radiusOfAge(lastAge + 1f / 60f)
        println("pipe: the hoop left at step $goneAt, $lastAge s old, radius $radius against ${pipe.projection.radiusAtCorners} at the corners")
        assertTrue(goneAt > 0, "the hoop leaves")
        assertTrue(radius >= pipe.projection.radiusAtCorners, "the hoop was still on screen when it left: $radius")
    }

    @Test
    fun aSeekClearsTheHoops() {
        val pipe = Pipe()
        val first = InjectedFrames.HIT_STEPS.first()
        var before = 0
        RenderHarness.forEachFrameOf(pipe, 64, 36, first + 20, VizPalette.Prism,
            source = { step ->
                // At first + 10 the time jumps back a whole second, as a seek does.
                val at = if (step >= first + 10) step - 60 else step
                InjectedFrames.frame(if (step <= first) VizDriver.LowHit else null, at)
            }) { _, step -> if (step == first + 9) before = pipe.hoops.count }
        println("pipe: ${before} hoops before the seek, ${pipe.hoops.count} after")
        assertTrue(before == 1 && pipe.hoops.count == 0, "a seek clears the hoops")
    }

    @Test
    fun theFirstFrameShowsTheWallBeforeAnyHit() {
        val image = RenderHarness.render(Pipe(), 160, 90, 1, Pipe.LOOK.palette, RenderHarness.Song.Silence)
        val values = IntArray(160 * 90) { (luma(image.getRGB(it % 160, it / 160)) * 255f).toInt() }.sorted()
        val p10 = values[values.size / 10]
        val p50 = values[values.size / 2]
        val p90 = values[values.size * 9 / 10]
        println("pipe: the first silent frame in grey reads P10 $p10, P50 $p50, P90 $p90")
        // The resting wall is dark by design; its brightest tenth still reaches the darkest tenth of a lit frame.
        assertTrue(p90 >= 9 && p90 - p10 >= 6, "the wall reads in grey before the first hit: $p10, $p50, $p90")
        assertTrue(p90 < 90, "a silent wall stays dark: P90 $p90")
    }

    @Test
    fun silenceHoldsThePictureStill() {
        val pipe = Pipe()
        var previous: IntArray? = null
        var change = 0f
        var counted = 0
        RenderHarness.forEachFrame(pipe, 160, 90, 180, VizPalette.Prism, RenderHarness.Song.Silence) { bitmap, step ->
            val pixels = IntArray(160 * 90).also { bitmap.readPixels(it) }
            if (step >= 60) {
                previous?.let { old ->
                    change += old.indices.sumOf { abs(luma(old[it]) - luma(pixels[it])).toDouble() }.toFloat() / pixels.size
                    counted++
                }
            }
            previous = pixels
        }
        val mean = change / counted.coerceAtLeast(1)
        println("pipe: silence moved $mean a frame")
        assertEquals(0, pipe.hoops.count, "no hoop in silence")
        assertTrue(mean < 0.0005f, "the wall stands still in silence, changed $mean")
    }

    @Test
    fun theLivelySongDrawsHoopsWithoutBlowingOut() {
        var ink = 0f
        var blown = 0f
        var hoops = 0
        val pipe = Pipe()
        RenderHarness.forEachFrame(pipe, 320, 180, 300, Pipe.LOOK.palette, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 120) return@forEachFrame
            val pixels = IntArray(320 * 180).also { bitmap.readPixels(it) }
            ink = maxOf(ink, pixels.count { luma(it) > 0.15f } / pixels.size.toFloat())
            blown = maxOf(blown, pixels.count { luma(it) > 0.97f } / pixels.size.toFloat())
            hoops = maxOf(hoops, pipe.hoops.count)
        }
        println("pipe: ink $ink, blown $blown, up to $hoops hoops")
        assertTrue(hoops >= 3, "the drums keep several hoops in the tunnel, had $hoops")
        assertTrue(ink > 0.03f, "the hoops light the tunnel, had $ink")
        assertTrue(blown < 0.01f, "the hoops are lines, not white areas: $blown blown out")
    }

    @Test
    fun reducedMotionLightsTheRibsInTurnInsteadOfSendingHoops() {
        val pipe = Pipe()
        val lit = ArrayList<Int>()
        RenderHarness.forEachFrameOf(pipe, 64, 36, 200, VizPalette.Prism,
            source = { InjectedFrames.frame(VizDriver.LowHit, it) },
            beforeDraw = { it.motionScale = 0.15f }) { _, step ->
            if (step in InjectedFrames.HIT_STEPS) {
                lit += pipe.hoops.ribLight.indices.maxBy { pipe.hoops.ribLight[it] }
            }
        }
        println("pipe: with reduced motion the hits light ribs $lit and leave ${pipe.hoops.count} hoops")
        assertEquals(0, pipe.hoops.count, "reduced motion sends no hoop")
        assertEquals(lit.size, lit.toSet().size, "each hit lights the next rib")
    }

    @Test
    fun aSectionEasesTheBendOverSeconds() {
        val pipe = Pipe()
        val start = BendProjection.BEND_X to BendProjection.BEND_Y
        var oneSecond = 0f
        RenderHarness.forEachFrameOf(pipe, 64, 36, InjectedFrames.STRUCTURE_STEP + 600, VizPalette.Prism,
            source = { InjectedFrames.frame(VizDriver.Section, it) }) { _, step ->
            if (step == InjectedFrames.STRUCTURE_STEP + 60) oneSecond = abs(pipe.bendX - start.first) + abs(pipe.bendY - start.second)
        }
        val total = abs(pipe.bendX - start.first) + abs(pipe.bendY - start.second) + abs(pipe.roll)
        println("pipe: the bend moved $oneSecond after a second and $total after ten")
        assertTrue(total > 0.05f, "a section moves the bend")
        assertTrue(oneSecond < 0.6f * total, "the bend eases and does not cut")
    }

    @Test
    fun aBirthUncoversAJointAndAMorphTurnsTheReflections() {
        val pipe = Pipe()
        assertEquals(Pipe.FORMS[0], pipe.forms.form)
        RenderHarness.forEachFrame(pipe, 64, 36, 3600, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ -> }
        println("pipe: ${pipe.forms.morphs} morphs and ${pipe.forms.births} births in a minute of drums, now ${pipe.forms.form}")
        assertTrue(pipe.forms.morphs >= 1, "a minute of drums morphs the reflections")
        assertTrue(pipe.forms.form in Pipe.FORMS)
    }

    @Test
    fun everyPaletteKeepsTheEndsApartAndHoldsNoSaturatedRed() {
        val prism = RenderHarness.render(Pipe(), 160, 90, 300, VizPalette.Prism, RenderHarness.Song.Lively)
        val fire = RenderHarness.render(Pipe(), 160, 90, 300, VizPalette.Fire, RenderHarness.Song.Lively)
        val change = meanDifference(prism, fire)
        println("pipe: Prism and Fire differ by $change")
        assertTrue(change > 0.03f, "the palette colours the tunnel, Prism and Fire differ by $change")
        assertEquals(Pipe.LOOK.palette, io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor(VizPalette.Artist, Pipe()))
        for (red in listOf(Pipe.CLAY, Pipe.BONE)) assertTrue(SilkWeave.redShare(red) <= SilkWeave.RED_SHARE_LIMIT)
    }

    /** The age the lookup gives back for the hoop nearest [age], read as the shader reads it. */
    private fun recoveredAge(history: HoopHistory, age: Float): Float {
        val f = age / BendProjection.LONGEST * (HoopHistory.SAMPLES - 1)
        var best = Float.MAX_VALUE
        var bestAge = -1f
        for (j in listOf(f.toInt(), f.toInt() + 1)) {
            val pixel = history.lut.pixels[j]
            if (pixel and 0xFF == 0) continue
            val encoded = (pixel shr 16 and 0xFF) * 256 + (pixel shr 8 and 0xFF)
            val distance = (encoded / 65535f * 2f - 1f) * HoopHistory.WINDOW
            val eventAge = j * HoopHistory.STEP - distance
            if (abs(age - eventAge) < best) {
                best = abs(age - eventAge)
                bestAge = eventAge
            }
        }
        return bestAge
    }

    private fun meanDifference(a: BufferedImage, b: BufferedImage): Float {
        var total = 0L
        for (y in 0 until a.height) for (x in 0 until a.width) {
            val p = a.getRGB(x, y)
            val q = b.getRGB(x, y)
            total += abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)) +
                abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)) + abs((p and 0xFF) - (q and 0xFF))
        }
        return total / (a.width * a.height * 3f * 255f)
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f
}
