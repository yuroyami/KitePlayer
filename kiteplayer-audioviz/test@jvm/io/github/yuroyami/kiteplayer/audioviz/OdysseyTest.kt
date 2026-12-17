package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.artistLookOf
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.Odyssey
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.OrbitPose
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Odyssey: a still gas giant in the lower right whose ring and cloud belts show the music. */
class OdysseyTest {

    init { useSkiaGraphics() }

    private fun pose(aspect: Float): OrbitPose = OrbitPose().also { it.fit(aspect) }

    /** The leftmost share across row [y] that the planet covers, or 2 when it covers none. */
    private fun limbAcross(pose: OrbitPose, y: Float): Float {
        val ray = FloatArray(3)
        for (i in 0..2000) {
            val x = i / 2000f
            pose.rayThrough(x, y, ray)
            if (pose.planetHit(ray) > 0f) return x
        }
        return 2f
    }

    /** The topmost share down column [x] that the planet covers, or 2 when it covers none. */
    private fun limbDown(pose: OrbitPose, x: Float): Float {
        val ray = FloatArray(3)
        for (i in 0..2000) {
            val y = i / 2000f
            pose.rayThrough(x, y, ray)
            if (pose.planetHit(ray) > 0f) return y
        }
        return 2f
    }

    @Test
    fun theLimbRunsThroughTheTargetsPointsInAWideView() {
        val pose = pose(16f / 9f)
        val bottom = limbAcross(pose, 0.999f)
        val middle = limbAcross(pose, 0.355f)
        val right = limbDown(pose, 0.999f)
        println("odyssey: the limb meets the bottom at $bottom, row 0.355 at $middle, the right edge at $right")
        assertEquals(0.663f, bottom, 0.02f, "the limb enters the bottom edge near 0.663")
        assertEquals(0.579f, middle, 0.02f, "the limb passes the bright point near (0.579, 0.355)")
        assertEquals(0.22f, right, 0.02f, "the limb leaves near (1, 0.22)")
        // A plain sphere mask: the corner below the limb is planet, the top left is not.
        val ray = FloatArray(3)
        pose.rayThrough(0.95f, 0.95f, ray)
        assertTrue(pose.planetHit(ray) > 0f, "the lower right corner is planet")
        pose.rayThrough(0.05f, 0.05f, ray)
        assertTrue(pose.planetHit(ray) < 0f, "the upper left corner is not planet")
    }

    @Test
    fun theRingShowsAsALoopAroundADarkGap() {
        for (aspect in listOf(16f / 9f, 20f / 9f, 4f / 3f)) {
            val pose = pose(aspect)
            val counts = IntArray(4)
            var near = 0
            var far = 0
            var nearOverPlanet = 0
            var gapColumns = 0
            val ray = FloatArray(3)
            val c = pose.centre
            for (i in 0 until 160) {
                // Down each column: the far side, then dark sky, then the near side.
                var stage = 0
                for (j in 0 until 90) {
                    val x = (i + 0.5f) / 160f
                    val y = (j + 0.5f) / 90f
                    val kind = pose.classify(x, y)
                    counts[kind]++
                    var side = 0
                    if (kind == OrbitPose.RING_FRONT) {
                        pose.rayThrough(x, y, ray)
                        // A ring point beyond the plane through the planet's centre is on the far side.
                        val t = pose.planeHit(ray)
                        val beyond = (ray[0] * t - c[0]) * c[0] + (ray[1] * t - c[1]) * c[1] + (ray[2] * t - c[2]) * c[2] > 0f
                        if (beyond) { far++; side = 1 } else { near++; side = 2 }
                        if (!beyond && pose.planetHit(ray) > 0f) nearOverPlanet++
                    }
                    stage = when {
                        stage == 0 && side == 1 -> 1
                        stage == 1 && kind == OrbitPose.SPACE -> 2
                        stage == 2 && side == 2 -> 3
                        else -> stage
                    }
                }
                if (stage == 3) gapColumns++
            }
            val shown = counts[2].toFloat() / (160 * 90)
            // The disc counts where the near side covers it, as in the target.
            val disc = (counts[1] + counts[3] + nearOverPlanet).toFloat() / (160 * 90)
            // The turn of the loop stays inside the frame: no ring touches the left edge.
            val leftEdge = (0 until 90).count { pose.classify(0.002f, (it + 0.5f) / 90f) == OrbitPose.RING_FRONT }
            println("odyssey: aspect $aspect space ${counts[0]}, planet ${counts[1]}, far side $far, near side $near, " +
                "hidden behind the planet ${counts[3]}, near side over the planet $nearOverPlanet, gap columns $gapColumns, " +
                "disc $disc, ring on the left edge $leftEdge")
            assertTrue(far > 0, "the far side shows at aspect $aspect")
            assertTrue(counts[3] > 0, "the far side passes behind the planet at aspect $aspect")
            assertTrue(nearOverPlanet > 0, "the near side crosses in front of the planet at aspect $aspect")
            assertTrue(gapColumns > 0, "dark sky lies between the far and the near side at aspect $aspect")
            assertTrue(shown < 0.6f, "the ring covers less than 60 percent of the view at aspect $aspect: $shown")
            assertTrue(disc > 0.3f, "the planet covers more than 30 percent of the view at aspect $aspect: $disc")
            assertEquals(0, leftEdge, "the turn of the loop stays inside the frame at aspect $aspect")
            assertEquals(OrbitPose.SPACE, pose.classify(0.05f, 0.95f), "the lower left corner stays empty")
        }
    }

    @Test
    fun thePortraitViewKeepsThePlanetRightAndTheUpperLeftClear() {
        val pose = pose(9f / 16f)
        val ray = FloatArray(3)
        var high = 0
        for (j in 0 until 40) for (i in 0 until 45) {
            pose.rayThrough((i + 0.5f) / 100f, (j + 0.5f) / 100f, ray)
            if (pose.planetHit(ray) > 0f) high++
        }
        val across = limbAcross(pose, 0.614f)
        println("odyssey: portrait limb at $across across row 0.614, $high planet samples in the upper left")
        assertEquals(0, high, "no planet in the upper left")
        assertEquals(0.412f, across, 0.02f, "the limb passes near (0.412, 0.614)")
    }

    @Test
    fun aRayAlongTheRingPlaneMeetsNoRing() {
        val pose = pose(16f / 9f)
        // A ray square to the pole lies in a plane parallel to the ring plane.
        val p = pose.pole
        val sideways = floatArrayOf(-p[1], p[0], 0f)
        val l = kotlin.math.sqrt(sideways[0] * sideways[0] + sideways[1] * sideways[1])
        for (i in 0..1) sideways[i] /= l
        assertEquals(-1f, pose.planeHit(sideways), "a zero denominator gives no hit")
        assertEquals(-1f, pose.ringRadius(sideways))
    }

    @Test
    fun thePlanetsShadowCrossesTheRingWithASoftEdge() {
        val pose = pose(16f / 9f)
        val sun = FloatArray(3)
        pose.sunAt(Odyssey.SUN_ANGLES[Odyssey.SUNRISE], sun)
        // Walk a line on the ring plane from the shadow's middle sideways out of it.
        val c = pose.centre
        val r = pose.radius
        val away = floatArrayOf(-sun[0], -sun[1], -sun[2])
        val side = floatArrayOf(
            pose.pole[1] * away[2] - pose.pole[2] * away[1],
            pose.pole[2] * away[0] - pose.pole[0] * away[2],
            pose.pole[0] * away[1] - pose.pole[1] * away[0],
        )
        val sl = kotlin.math.sqrt(side[0] * side[0] + side[1] * side[1] + side[2] * side[2])
        for (i in 0..2) side[i] /= sl
        val along = 1.4f * r
        val readings = (0..240).map { k ->
            val s = k / 240f * 1.5f * r
            pose.sunOnRing(c[0] + away[0] * along + side[0] * s, c[1] + away[1] * along + side[1] * s,
                c[2] + away[2] * along + side[2] * s, sun)
        }
        println("odyssey: sunlight across the shadow edge ${readings.joinToString { "%.2f".format(it) }}")
        assertTrue(readings.first() < 0.05f, "the shadow's middle is dark")
        assertTrue(readings.last() > 0.95f, "outside the shadow is lit")
        assertTrue(readings.zipWithNext().all { (a, b) -> b >= a - 1e-4f }, "the light only rises out of the shadow")
        assertTrue(readings.count { it in 0.1f..0.9f } >= 2, "the edge is a penumbra, not a step")
        // The far side of the planet from the sun is never shadowed.
        assertEquals(1f, pose.sunOnRing(c[0] + sun[0] * 1.4f * r, c[1] + sun[1] * 1.4f * r, c[2] + sun[2] * 1.4f * r, sun))
    }

    @Test
    fun aLowHitsWaveCrossesTheRingInSevenTenthsOfASecond() {
        for ((q, age) in listOf(0f to 0f, 0.5f to 0.35f, 1f to 0.7f)) {
            assertEquals(1f, OrbitPose.waveAt(q, age), 0.02f, "the crest is at q = $q after $age s")
        }
        // Away from the crest the ring is still, and just behind it lies the shallow trough.
        assertTrue(abs(OrbitPose.waveAt(1f, 0f)) < 0.01f, "the outer edge is still at the hit")
        assertTrue(abs(OrbitPose.waveAt(0f, 0.7f)) < 0.01f, "the inner edge is still once the wave is out")
        val trough = OrbitPose.waveAt(0.4f, 0.35f)
        assertTrue(trough < 0f && trough > -0.4f, "a shallow trough trails the crest, had $trough")

        // In the drawing: a hit starts a wave at its strength, and reduced motion weakens it.
        val full = Odyssey()
        val calm = Odyssey()
        val hit = InjectedFrames.HIT_STEPS[0]
        RenderHarness.forEachFrameOf(full, 64, 36, hit + 1, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step == hit) VizDriver.LowHit else null, step) }) { _, _ -> }
        RenderHarness.forEachFrameOf(calm, 64, 36, hit + 1, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step == hit) VizDriver.LowHit else null, step) },
            beforeDraw = { it.motionScale = 0f }) { _, _ -> }
        val strongest = (0 until Odyssey.WAVES).maxOf { full.wave(it).first }
        val calmest = (0 until Odyssey.WAVES).maxOf { calm.wave(it).first }
        println("odyssey: a low hit starts a wave of $strongest, and $calmest under reduced motion")
        assertTrue(strongest > 0.5f, "a low hit starts a wave, had $strongest")
        assertTrue(calmest in 0.05f..strongest * 0.5f, "reduced motion weakens the wave and keeps it: $calmest")
    }

    @Test
    fun aDropEasesTheSunToSunriseOverEightHeardSeconds() {
        val planet = Odyssey()
        val readings = HashMap<Int, Float>()
        val at = InjectedFrames.STRUCTURE_STEP
        RenderHarness.forEachFrameOf(planet, 32, 18, at + 8 * 60 + 30, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) },
            beforeDraw = { if (readings.isEmpty()) planet.showForm(Odyssey.ECLIPSE) }) { _, step ->
            readings[step] = planet.sunBehind
        }
        val start = Odyssey.SUN_ANGLES[Odyssey.ECLIPSE]
        val goal = Odyssey.SUN_ANGLES[Odyssey.SUNRISE]
        val second = readings.getValue(at + 60)
        val half = readings.getValue(at + 4 * 60)
        val nearlyDone = readings.getValue(at + 7 * 60)
        val done = readings.getValue(at + 8 * 60 + 20)
        println("odyssey: the sun from $start toward $goal: $second after 1 s, $half after 4 s, $nearlyDone after 7 s, $done after 8 s")
        assertEquals("Sunrise", planet.forms.form)
        assertEquals(start, readings.getValue(at - 1), 1e-4f, "the sun holds until the drop")
        assertTrue(second > start + 0.02f, "the sun starts to move at once: $second")
        assertTrue(half in start..goal && nearlyDone in half..goal && nearlyDone < goal, "the sun eases all the way: $half, $nearlyDone")
        assertEquals(goal, done, 1e-4f, "the sunrise ends after eight heard seconds")
    }

    @Test
    fun aSectionSwingsTheSunAndABreakdownTakesItIntoShadow() {
        val sectioned = Odyssey()
        RenderHarness.forEachFrameOf(sectioned, 32, 18, 90, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.Section, step) }) { _, _ -> }
        assertEquals("Eclipse", sectioned.forms.form, "a section swings the sunrise round to the eclipse")

        val broken = Odyssey()
        RenderHarness.forEachFrameOf(broken, 32, 18, 90, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.Breakdown, step) }) { _, _ -> }
        assertEquals("Shadow", broken.forms.form)
        assertTrue(broken.sunBehind < Odyssey.SUN_ANGLES[Odyssey.SUNRISE], "a breakdown starts to move the sun further behind")
    }

    /** The mean luma of a [width] by [height] render at [step] of the drum loop, with the given settings. */
    private fun lumaOf(planet: Odyssey, width: Int, height: Int, step: Int, palette: VizPalette = VizPalette.Artist): FloatArray {
        var out = FloatArray(0)
        RenderHarness.forEachFrame(planet, width, height, step + 1, palette, RenderHarness.Song.Lively) { bitmap, at ->
            if (at == step) {
                val pixels = IntArray(width * height).also { bitmap.readPixels(it) }
                out = FloatArray(pixels.size) { luma(pixels[it]) }
            }
        }
        return out
    }

    @Test
    fun theFarArcHidesBehindThePlanetAndTheNearArcDrawsInFront() {
        val bright = Odyssey().also { it.params.first { p -> p.name == "Ring light" }.value = 1.5f }
        val dim = Odyssey().also { it.params.first { p -> p.name == "Ring light" }.value = 0.4f }
        val a = lumaOf(bright, 160, 90, 40)
        val b = lumaOf(dim, 160, 90, 40)
        val pose = bright.pose
        var behind = 0f
        var behindCount = 0
        var front = 0f
        var frontCount = 0
        for (j in 0 until 90) for (i in 0 until 160) {
            val kind = pose.classify((i + 0.5f) / 160f, (j + 0.5f) / 90f)
            val change = abs(a[j * 160 + i] - b[j * 160 + i])
            if (kind == OrbitPose.RING_BEHIND) { behind += change; behindCount++ }
            if (kind == OrbitPose.RING_FRONT) { front += change; frontCount++ }
        }
        behind /= max(1, behindCount)
        front /= max(1, frontCount)
        println("odyssey: the ring light changes the near arc by $front and the hidden far arc by $behind")
        assertTrue(front > 0.03f, "the ring in front answers its light, changed $front")
        assertTrue(behind < front * 0.1f, "the ring behind the planet adds nothing, changed $behind")
    }

    @Test
    fun theDrawingReadsLikeTheTargetAndNothingBlowsOut() {
        val lumas = lumaOf(Odyssey(), 320, 180, 120).sorted()
        val p10 = lumas[lumas.size / 10] * 255f
        val p50 = lumas[lumas.size / 2] * 255f
        val p90 = lumas[lumas.size * 9 / 10] * 255f
        val blown = lumas.count { it > 0.97f } / lumas.size.toFloat()
        println("odyssey: brightness P10 $p10, P50 $p50, P90 $p90 (target 2, 34, 134), blown $blown")
        assertTrue(p10 < 12f, "space stays near black, P10 $p10")
        assertTrue(p50 in 15f..80f, "most of the picture is dark, P50 $p50")
        assertTrue(p90 in 80f..210f, "the ring and the limb are bright, P90 $p90")
        assertTrue(blown < 0.01f, "only a thin line of the limb may clip, had $blown")
    }

    @Test
    fun theMeanLightChangesSmoothlyWithNoBeatPumping() {
        val planet = Odyssey()
        var previous = Float.NaN
        var previousDisc = Float.NaN
        var biggest = 0f
        var biggestDisc = 0f
        RenderHarness.forEachFrame(planet, 96, 54, 600, VizPalette.Artist, RenderHarness.Song.Lively,
            beforeDraw = { it.lightScale = 1f }) { bitmap, step ->
            val pixels = IntArray(96 * 54).also { bitmap.readPixels(it) }
            var disc = 0f
            var discCount = 0
            for (j in 0 until 54) for (i in 0 until 96) {
                if (planet.pose.classify((i + 0.5f) / 96f, (j + 0.5f) / 54f) != OrbitPose.PLANET) continue
                disc += luma(pixels[j * 96 + i])
                discCount++
            }
            disc /= max(1, discCount)
            val mean = pixels.sumOf { luma(it).toDouble() }.toFloat() / pixels.size
            if (step > 60 && !previous.isNaN()) {
                biggest = max(biggest, abs(mean - previous))
                biggestDisc = max(biggestDisc, abs(disc - previousDisc))
            }
            previous = mean
            previousDisc = disc
        }
        println("odyssey: the mean light moved at most $biggest in one frame, on the clear disc $biggestDisc")
        // The ring's waves answer the hits, so the whole frame may step a little; the planet's light may not.
        assertTrue(biggest < 0.025f, "the mean light changes in small steps, moved $biggest in one frame")
        assertTrue(biggestDisc < 0.006f, "the planet's exposure never pumps with the beat, moved $biggestDisc in one frame")
    }

    @Test
    fun aSingleToneLightsOneRingletAndOneBelt() {
        val odyssey = Odyssey()
        RenderHarness.forEachFrameOf(odyssey, 64, 36, 90, VizPalette.Prism,
            source = { step ->
                val frame = InjectedFrames.frame(VizDriver.Bands, step.coerceAtLeast(InjectedFrames.STEP_AT))
                for (band in frame.bands.indices) frame.bands[band] = if (band == 20) 0.85f else 0.02f
                frame
            }) { _, _ -> }
        val ringlets = odyssey.ringletLevels()
        val belts = odyssey.newestBelts()
        val brightRinglets = ringlets.count { it > 0.5f }
        val brightBelts = belts.count { it > 0.5f }
        println("odyssey: a single tone lit $brightRinglets ringlets and $brightBelts belts")
        assertTrue(brightRinglets in 1..2, "one ringlet lights, with its neighbour at most, had $brightRinglets")
        assertEquals(1, brightBelts, "one belt lights")
    }

    @Test
    fun theNewestCloudColumnSitsOnALitMeridianInView() {
        val changed = Odyssey()
        val steady = Odyssey()
        val w = 160
        val h = 90
        val a230 = IntArray(w * h)
        val b230 = IntArray(w * h)
        RenderHarness.forEachFrameOf(changed, w, h, 231, VizPalette.Artist,
            source = { step -> if (step < 200) InjectedFrames.toneFrame(step, lowBand = true) else inverted(InjectedFrames.toneFrame(step, lowBand = true)) }) { bitmap, step ->
            if (step == 230) bitmap.readPixels(a230)
        }
        RenderHarness.forEachFrameOf(steady, w, h, 231, VizPalette.Artist,
            source = { step -> InjectedFrames.toneFrame(step, lowBand = true) }) { bitmap, step ->
            if (step == 230) bitmap.readPixels(b230)
        }
        val (fx, fy) = steady.faceScreen()
        println("odyssey: the newest meridian meets the disc at ($fx, $fy)")
        assertTrue(fx in 0.05f..0.95f && fy in 0.05f..0.95f, "the newest meridian is in view")
        val pose = steady.pose
        val ray = FloatArray(3)
        pose.rayThrough(fx, fy, ray)
        assertTrue(pose.planetHit(ray) > 0f, "the newest meridian lies on the planet")
        val near = patchDifference(a230, b230, fx * w, fy * h, w, h)
        println("odyssey: half a second after the change the newest meridian changed by $near")
        assertTrue(near > 0.01f, "the newest column shows on the lit meridian, changed $near")
    }

    @Test
    fun aBirthSeedsAStormThatDriftsWithItsBelt() {
        val planet = Odyssey()
        val xs = FloatArray(2)
        val centroids = FloatArray(2)
        val counts = IntArray(2)
        RenderHarness.forEachFrameOf(planet, 64, 36, 130, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(null, step) }) { _, step ->
            if (step == 60) planet.birth()
            val at = when (step) { 70 -> 0; 129 -> 1; else -> -1 }
            if (at >= 0) {
                counts[at] = planet.stormCount
                xs[at] = planet.stormX(0)
                centroids[at] = planet.cloudInkCentroidX()
            }
        }
        val moved = xs[1] - xs[0]
        val inkMoved = centroids[1] - centroids[0]
        println("odyssey: storm x ${xs[0]} to ${xs[1]}, ink centroid ${centroids[0]} to ${centroids[1]}")
        assertEquals(1, counts[0])
        assertEquals(1, counts[1])
        assertTrue(abs(moved) > 0.1f, "the storm should drift with its belt, moved $moved")
        assertTrue(inkMoved * moved > 0f && abs(inkMoved) > 0.5f * abs(moved),
            "the storm's ink should travel with it: storm $moved, ink $inkMoved")
    }

    @Test
    fun theCloudFieldIsEmptyAndStillInSilence() {
        val planet = Odyssey()
        var most = 0f
        RenderHarness.forEachFrame(planet, 64, 36, 120, VizPalette.Prism, RenderHarness.Song.Silence) { _, _ ->
            most = maxOf(most, planet.cloudInkShare())
        }
        assertEquals(0f, most)
    }

    @Test
    fun silenceHoldsThePlanetStill() {
        var previous: IntArray? = null
        var worst = 0f
        var firstInk = 0f
        RenderHarness.forEachFrame(Odyssey(), 160, 90, 120, VizPalette.Artist, RenderHarness.Song.Silence) { bitmap, step ->
            val pixels = IntArray(160 * 90)
            bitmap.readPixels(pixels)
            if (step == 0) firstInk = pixels.count { luma(it) > 0.06f } / pixels.size.toFloat()
            if (step >= 30) previous?.let { old ->
                worst = maxOf(worst, old.indices.sumOf { abs(luma(old[it]) - luma(pixels[it])).toDouble() }.toFloat() / pixels.size)
            }
            previous = pixels
        }
        println("odyssey: silence changed at most $worst a frame, first frame ink $firstInk")
        assertTrue(worst < 0.0002f, "the planet hangs still in a silence, changed $worst")
        assertTrue(firstInk > 0.1f, "the first frame already shows the planet and its ring, had $firstInk")
    }

    @Test
    fun aMorphLeansThePoleALittleAndReducedMotionHoldsIt() {
        val planet = Odyssey()
        val held = Odyssey()
        var leaned = 0f
        for ((drawing, motion) in listOf(planet to 1f, held to 0f)) {
            RenderHarness.forEachFrame(drawing, 32, 18, 3600, VizPalette.Prism, RenderHarness.Song.Lively,
                beforeDraw = { it.motionScale = motion }) { _, _ ->
                if (drawing === planet) leaned = max(leaned, abs(planet.leanValue))
            }
        }
        println("odyssey: ${planet.forms.morphs} morphs leaned the pole by up to $leaned radians; held at ${held.leanValue}")
        assertTrue(planet.forms.morphs > 0 && leaned in 0.01f..0.05f, "a morph leans the pole slightly, by $leaned")
        assertEquals(0f, held.leanValue, "reduced motion holds the pose")
    }

    @Test
    fun theLightFollowsTheLongLoudnessAndKeepsAThirdInSilence() {
        val quiet = Odyssey()
        RenderHarness.forEachFrame(quiet, 32, 18, 120, VizPalette.Prism, RenderHarness.Song.Silence) { _, _ -> }
        val loud = Odyssey()
        RenderHarness.forEachFrame(loud, 32, 18, 300, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ -> }
        println("odyssey: lift ${loud.liftValue} on the drum loop, ${quiet.liftValue} in a silence")
        assertEquals(Odyssey.IDLE_LIGHT, quiet.liftValue, 0.02f, "a silence keeps the idle light")
        assertTrue(loud.liftValue > quiet.liftValue + 0.1f, "loud music lifts the light")
    }

    @Test
    fun theArtistLookIsOdysseysOwnAndTheRingStaysColdUnderEveryPalette() {
        val planet = Odyssey()
        val look = assertNotNull(artistLookOf(planet))
        assertSame(look.palette, paletteFor(VizPalette.Artist, planet))
        val warm = ArrayList<String>()
        for (palette in VizPalette.entries + VizPalette.Artist) {
            val lumas = IntArray(160 * 90)
            var ring = FloatArray(3)
            RenderHarness.forEachFrame(Odyssey(), 160, 90, 40, palette, RenderHarness.Song.Lively) { bitmap, step ->
                if (step != 39) return@forEachFrame
                bitmap.readPixels(lumas)
            }
            val pose = planet.pose.also { it.fit(16f / 9f) }
            var ringCount = 0
            for (j in 0 until 90) for (i in 0 until 160) {
                val kind = pose.classify((i + 0.5f) / 160f, (j + 0.5f) / 90f)
                val p = lumas[j * 160 + i]
                // The upper left, away from the limb's amber haze.
                if (kind == OrbitPose.RING_FRONT && j < 30 && i < 80) { ring = add(ring, p); ringCount++ }
            }
            // The ice itself is neutral; the translucent ring lets a little of the palette's sky through.
            val ice = planet.iceColour(palette)
            val iceChroma = chromaOf(ice)
            val chroma = chromaOf(ring)
            println("odyssey: ${palette.name} ice chroma $iceChroma, shown ring chroma $chroma over $ringCount pixels")
            if (iceChroma >= 0.08f) warm += "${palette.name}: the ice is tinted, chroma $iceChroma"
            if (ringCount == 0 || chroma >= 0.16f) warm += "${palette.name}: the shown ring is tinted, chroma $chroma"
        }
        assertTrue(warm.isEmpty(), "the ring stays a neutral ice under every palette: $warm")
    }

    private fun add(sum: FloatArray, pixel: Int): FloatArray = floatArrayOf(
        sum[0] + (pixel shr 16 and 0xFF) / 255f, sum[1] + (pixel shr 8 and 0xFF) / 255f, sum[2] + (pixel and 0xFF) / 255f,
    )

    /** The spread of a summed colour's channels over its brightest channel: 0 for a grey. */
    private fun chromaOf(sum: FloatArray): Float {
        val top = maxOf(sum[0], sum[1], sum[2])
        val bottom = minOf(sum[0], sum[1], sum[2])
        return if (top <= 0f) 0f else (top - bottom) / top
    }

    private fun inverted(base: SpectrumFrame): SpectrumFrame {
        val bands = FloatArray(base.bands.size) { if (base.bands[it] < 0.5f) 0.9f else 0f }
        return SpectrumFrame(
            ptsMicros = base.ptsMicros, bands = bands, peaks = bands, scope = base.scope,
            level = base.level, bass = base.bass, mid = base.mid, treble = base.treble, beat = 0f, pulse = 0f,
            bandsRel = bands, levelRel = base.levelRel, bassRel = base.bassRel, midRel = base.midRel,
            trebleRel = base.trebleRel, energy = base.energy, density = base.density, mood = base.mood,
            loudShort = base.loudShort, loudLong = base.loudLong, trend = base.trend,
            generation = base.generation, hasTimestamp = true, events = base.events,
        )
    }

    /** The mean luma difference over the 5 by 5 patch at [x], [y] of two frames. */
    private fun patchDifference(a: IntArray, b: IntArray, x: Float, y: Float, w: Int, h: Int): Float {
        var total = 0f
        var count = 0
        for (dy in -2..2) for (dx in -2..2) {
            val px = (x.toInt() + dx).coerceIn(0, w - 1)
            val py = (y.toInt() + dy).coerceIn(0, h - 1)
            total += abs(luma(a[py * w + px]) - luma(b[py * w + px]))
            count++
        }
        return total / count
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f
}
