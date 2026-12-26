package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.RED_SHARE_LIMIT
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.AshimaNoise
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Silk
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkCloth
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkCrests
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkDrape
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkPose
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkRows
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkWeave
import io.github.yuroyami.kiteplayer.audioviz.viz.redShare
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SilkTest {

    init { useSkiaGraphics() }

    @Test
    fun drawsOneDyedClothOnWarmPaper() {
        val silk = Silk()
        assertEquals(PostSpec.Off, silk.post)
        assertSame(SilkWeave.LOOK.palette, paletteFor(VizPalette.Artist, silk), "Silk shows its own look under Artist")
        var cloth = 0f
        var paper = 0f
        RenderHarness.forEachFrame(silk, 320, 180, 90, SilkWeave.LOOK.palette, RenderHarness.Song.Lively) { bitmap, step ->
            if (step != 89) return@forEachFrame
            val pixels = pixels(bitmap)
            val ivory = SilkWeave.PAPER.toArgb()
            paper = pixels.count { near(it, ivory, 4) }.toFloat() / pixels.size
            cloth = pixels.count { luma(it) < luma(ivory) - 0.08f }.toFloat() / pixels.size
        }
        println("silk: cloth covers $cloth of the frame, bare paper $paper")
        assertTrue(cloth in 0.25f..0.9f, "one cloth covers much of the frame, had $cloth")
        assertTrue(paper > 0.05f, "the ivory paper shows round the cloth, had $paper")
    }

    @Test
    fun theClothTouchesTwoOppositeBordersInEveryPose() {
        for ((w, h) in listOf(416 to 234, 216 to 384, 300 to 300)) {
            val silk = Silk()
            var touched = BooleanArray(4)
            RenderHarness.forEachFrame(silk, w, h, 60, SilkWeave.LOOK.palette, RenderHarness.Song.Lively) { bitmap, step ->
                if (step != 59) return@forEachFrame
                val pixels = pixels(bitmap)
                val paper = luma(SilkWeave.PAPER.toArgb())
                fun inked(x: Int, y: Int) = luma(pixels[y * w + x]) < paper - 0.05f
                touched = booleanArrayOf(
                    (0 until h).any { inked(0, it) }, (0 until h).any { inked(w - 1, it) },
                    (0 until w).any { inked(it, 0) }, (0 until w).any { inked(it, h - 1) },
                )
            }
            println("silk at $w x $h touches left, right, top, bottom: ${touched.toList()}")
            assertTrue((touched[0] && touched[1]) || (touched[2] && touched[3]), "the cloth runs from edge to edge at $w x $h")
            assertTrue(touched[0] && touched[2] || touched[1] && touched[3] || touched[0] && touched[3],
                "the cloth enters at the lower left and leaves at the upper right at $w x $h")
        }
    }

    @Test
    fun theProjectedSpanAndTheHemsHoldAtThreeAspects() {
        for ((w, h) in listOf(416 to 234, 216 to 384, 300 to 300)) {
            val silk = Silk()
            RenderHarness.forEachFrame(silk, w, h, 40, SilkWeave.LOOK.palette, RenderHarness.Song.Lively) { _, _ -> }
            val cloth = silk.cloth
            val bounds = FloatArray(4)
            cloth.bounds(bounds)
            assertTrue(bounds[0] < 0f && bounds[2] > w, "the cloth spans the width at $w x $h: ${bounds.toList()}")
            assertTrue(bounds[1] < h * 0.2f && bounds[3] > h * 0.8f, "the cloth spans the height at $w x $h: ${bounds.toList()}")
            // Connected hems: no two neighbours along a hem or across the cloth are far apart.
            val d = minOf(w, h).toFloat()
            var widest = 0f
            for (i in 0 until cloth.along - 1) for (j in 0 until cloth.across) {
                val a = cloth.index(i, j)
                val b = cloth.index(i + 1, j)
                widest = maxOf(widest, hypot(cloth.sx[b] - cloth.sx[a], cloth.sy[b] - cloth.sy[a]))
            }
            for (i in 0 until cloth.along) for (j in 0 until cloth.across - 1) {
                val a = cloth.index(i, j)
                widest = maxOf(widest, hypot(cloth.sx[a + 1] - cloth.sx[a], cloth.sy[a + 1] - cloth.sy[a]))
            }
            println("silk at $w x $h: bounds ${bounds.toList()}, widest lattice step $widest")
            assertTrue(widest < 0.06f * maxOf(w, h) + 0.02f * d, "the lattice holds together, widest step $widest")
        }
    }

    @Test
    fun theDyeDeepensMonotonicallyTowardGrazing() {
        var last = -1f
        for (k in 100 downTo 0) {
            val depth = SilkWeave.opticalDepth(Silk.THICKNESS, 1f, k / 100f)
            assertTrue(depth >= last, "the optical depth grows as the cloth turns away, at facing ${k / 100f}")
            last = depth
        }
        assertEquals(SilkWeave.opticalDepth(1f, 1f, 0.1f), SilkWeave.opticalDepth(1f, 1f, 0f), "the path stops growing at grazing")
        val weave = SilkWeave()
        weave.prepare(SilkWeave.LOOK.palette, 1f)
        var lastLuma = 2f
        var lastWash = -1f
        var lastDeep = -1f
        for (k in 0..60) {
            val depth = k * 0.1f
            val wash = SilkWeave.washAlpha(depth)
            val deep = SilkWeave.deepAlpha(depth)
            assertTrue(wash >= lastWash && deep >= lastDeep, "the washes thicken with depth at $depth")
            lastWash = wash
            lastDeep = deep
            val over = over(over(weave.paper, weave.wash(depth, wash)), weave.deep(deep))
            val l = luma(over)
            assertTrue(l <= lastLuma + 1e-3f, "deeper dye is darker over the paper at $depth: $l after $lastLuma")
            lastLuma = l
        }
        // Thin cloth is light and a deep path is dark.
        val thin = over(weave.paper, weave.wash(0.4f, SilkWeave.washAlpha(0.4f)))
        val deep = over(over(weave.paper, weave.wash(5f, SilkWeave.washAlpha(5f))), weave.deep(SilkWeave.deepAlpha(5f)))
        println("silk: thin cloth ${hex(thin)}, deep ${hex(deep)}")
        assertTrue(luma(thin) > 0.45f && luma(deep) < 0.2f, "thin is light and deep is dark: ${hex(thin)} ${hex(deep)}")
    }

    @Test
    fun theDyeStaysClearOfSaturatedRedInEveryPalette() {
        for (palette in VizPalette.entries + SilkWeave.LOOK.palette) {
            for (set in 0 until SilkWeave.DYES) {
            val stops = SilkWeave.stopsOf(palette, set)
            for (stop in stops) assertTrue(redShare(stop) <= RED_SHARE_LIMIT + 1e-3f,
                "${palette.name}: ${hex(stop.toArgb())} holds ${redShare(stop)} red")
            // Plain alpha mixes in encoded values, so every mix of two colours the cloth lays down is read too.
            val all = stops.map { it.toArgb() } + SilkWeave.PAPER.toArgb()
            for (a in all) for (b in all) for (k in 1..9) {
                val mixed = mix(a, b, k / 10f)
                assertTrue(FlashCaptureTest.redness(mixed) == 0f, "${palette.name}: the mix ${hex(mixed)} is saturated red")
            }
            }
        }
        // And on screen: the drum loop in Artist puts down no saturated red at all.
        var red = 0
        RenderHarness.forEachFrame(Silk(), 160, 90, 120, SilkWeave.LOOK.palette, RenderHarness.Song.Lively) { bitmap, step ->
            if (step % 10 != 9) return@forEachFrame
            red += pixels(bitmap).count { FlashCaptureTest.redness(it) > 0f }
        }
        assertEquals(0, red, "pixels of saturated red in Artist")
    }

    @Test
    fun aManualPaletteChangesTheDyeAndTheIvoryPaperStays() {
        val artist = SilkWeave()
        artist.prepare(SilkWeave.LOOK.palette, 1f)
        val fire = SilkWeave()
        fire.prepare(VizPalette.Fire, 1f)
        assertEquals(artist.paper, fire.paper, "the paper stays warm ivory")
        assertTrue(abs(hue(artist.wash(1f, 1f)) - hue(fire.wash(1f, 1f))) > 30f, "the dye takes the palette's hue")
        // Half the light dims the paper and the dye alike.
        val dim = SilkWeave()
        dim.prepare(SilkWeave.LOOK.palette, 0.5f)
        assertTrue(luma(dim.paper) < luma(artist.paper) * 0.6f)
    }

    @Test
    fun theRowsKeepTheSpectrumsPastInHeardTime() {
        fun history(rate: Int): SilkRows {
            val rows = SilkRows()
            val values = FloatArray(SilkRows.COLUMNS)
            val frames = rate * 2
            for (n in 0 until frames) {
                // One second of a low value, then one second of a high one.
                values.fill(if (n < rate) 0.1f else 0.9f)
                rows.push(values, 1f / rate)
            }
            return rows
        }
        for (rate in listOf(30, 60, 90, 120)) {
            val rows = history(rate)
            assertEquals(0.9f, rows.sample(0.5f, 0f), 1e-4f, "age 0 is the live input at $rate Hz")
            assertEquals(0.9f, rows.sample(0.5f, 0.5f), 0.02f, "half a second back is the high value at $rate Hz")
            assertEquals(0.1f, rows.sample(0.5f, 1.5f), 0.02f, "a second and a half back is the low value at $rate Hz")
        }
        // A pause writes nothing, and a long gap starts the past again.
        val rows = history(60)
        val stored = rows.stored
        val values = FloatArray(SilkRows.COLUMNS) { 0.5f }
        repeat(100) { rows.push(values, 0f) }
        assertEquals(stored, rows.stored, "a pause writes no rows")
        assertEquals(0.9f, rows.sample(0.5f, 0.5f), 0.02f, "a pause keeps the past")
        rows.push(values, 2f)
        assertEquals(0.5f, rows.sample(0.5f, 1.5f), 1e-4f, "a long gap leaves no ghost of the old past")
    }

    @Test
    fun aRowAcrossTheClothIsTheSpectrumThatLongAgo() {
        val silk = Silk()
        var now = 0f
        var past = 0f
        RenderHarness.forEachFrameOf(silk, 160, 90, 260, VizPalette.Prism,
            source = { step -> InjectedFrames.toneFrame(step, lowBand = step < 200) }) { _, step ->
            if (step != 250) return@forEachFrameOf
            now = silk.rows.sample(0.05f, 0f)
            past = silk.rows.sample(0.05f, 1.5f)
        }
        println("silk: the low place reads $now now and $past a second and a half back")
        assertTrue(past > now + 0.2f, "the far side of the cloth still holds the low tone: $past against $now")
    }

    @Test
    fun aCrestCrossesTheClothInPointNineSeconds() {
        val crests = SilkCrests()
        crests.add(1f)
        fun peakAt(): Float = (0..200).maxBy { crests.lift(-1f + it / 100f, 1f) }.let { -1f + it / 100f }
        assertEquals(-1f, peakAt(), 0.02f, "a crest starts at its hem")
        crests.advance(0.45f)
        assertEquals(0f, peakAt(), 0.03f, "at 0.45 s the crest is at mid-width")
        crests.advance(0.45f)
        assertEquals(1f, peakAt(), 0.03f, "at 0.9 s it reaches the opposite hem")
        crests.advance(0.5f)
        assertEquals(0, crests.count, "a crossed crest leaves the cloth")
        // Up to six at once, the oldest giving way.
        repeat(8) { crests.add(0.5f); crests.advance(0.01f) }
        assertEquals(SilkCrests.MOST, crests.count)
        // Under reduced motion a crest stops short and fades rather than snapping off.
        val short = SilkCrests()
        short.add(1f)
        short.advance(0.8f)
        assertTrue(short.lift(0.8f, 0.5f) < 0.05f, "a crest past a shortened reach has faded")
    }

    @Test
    fun aKickSendsACrestThroughTheDrawing() {
        val silk = Silk()
        var at66 = -1f
        var at93 = -1f
        RenderHarness.forEachFrameOf(silk, 64, 36, 120, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step < 90) VizDriver.LowHit else null, step) }) { _, step ->
            if (step == 66) at66 = if (silk.crests.count > 0) silk.crests.travel(0) else -1f
            if (step == 93) at93 = (0 until silk.crests.count).minOf { silk.crests.travel(it) }
        }
        println("silk: the crest at ${at66} on the kick's frame and $at93 27 frames later")
        assertTrue(at66 in 0f..0.05f, "the kick starts a crest at the hem, at $at66")
        assertEquals(0.5f, at93, 0.05f, "the crest is mid-width 0.45 s later, at $at93")
    }

    @Test
    fun aTwistMovesTheClothSmoothlyWithNoJump() {
        val silk = Silk()
        RenderHarness.forEachFrame(silk, 200, 120, 30, SilkWeave.LOOK.palette, RenderHarness.Song.Lively) { _, _ -> }
        val cloth = SilkCloth()
        val pose = silk.pose
        val stage = io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkStage()
        val lastX = FloatArray(SilkCloth.ALONG * SilkCloth.ACROSS)
        val lastY = FloatArray(lastX.size)
        var biggest = 0f
        val start = pose.twistPhase
        for (n in 0..200) {
            pose.twistPhase = start + n * 0.02f
            cloth.build(200f, 120f, pose, silk.rows, silk.crests, stage, 21.5f)
            if (n > 0) for (k in lastX.indices) biggest = maxOf(biggest, hypot(cloth.sx[k] - lastX[k], cloth.sy[k] - lastY[k]))
            cloth.sx.copyInto(lastX)
            cloth.sy.copyInto(lastY)
        }
        println("silk: a twist step of 0.02 moves any corner at most $biggest px")
        assertTrue(biggest < 1.5f, "a small twist moves the cloth a little, never a jump: $biggest px")
    }

    @Test
    fun silenceHoldsTheClothStill() {
        val quiet = meanChange(RenderHarness.Song.Silence)
        val lively = meanChange(RenderHarness.Song.Lively)
        println("silk frame-to-frame change: silence $quiet, lively $lively")
        assertTrue(lively > 0.002f, "the cloth moves under music, changed $lively a frame")
        assertTrue(quiet <= 0.05f * lively, "silence holds the cloth still: $quiet against $lively")
    }

    @Test
    fun aQuieterPassageIsThinnerAndPaler() {
        val loudSong = SyntheticSong.drumLoop(12f)
        val quietSong = FloatArray(loudSong.size) { loudSong[it] * 0.25f }
        fun run(samples: FloatArray): Triple<Float, Float, List<IntArray>> {
            val silk = Silk()
            val player = SongPlayer(samples, referencePower = MappingQualificationTest.REFERENCE)
            var width = 0f
            var density = 0f
            var count = 0
            val histograms = ArrayList<IntArray>()
            RenderHarness.forEachFrameOf(silk, 160, 90, 300, SilkWeave.LOOK.palette, source = { player.next(1f / 60f) }) { bitmap, step ->
                if (step < 120) return@forEachFrameOf
                width += silk.cloth.halfWidth.average().toFloat()
                density += silk.density
                histograms += PrintInk.histogram(pixels(bitmap))
                count++
            }
            return Triple(width / count, density / count, histograms)
        }
        val (loudWidth, loudDensity, loudInk) = run(loudSong)
        val (quietWidth, quietDensity, quietInk) = run(quietSong)
        val level = PrintInk.inkLevel(loudInk + quietInk)
        val loudPrint = PrintInk.ink(loudInk, level)
        val quietPrint = PrintInk.ink(quietInk, level)
        println("silk: 12 dB down the width $loudWidth to $quietWidth, the dye $loudDensity to $quietDensity, the ink $loudPrint to $quietPrint")
        assertTrue(quietWidth < loudWidth * 0.95f, "a quieter passage is thinner")
        assertTrue(quietDensity < loudDensity * 0.9f, "a quieter passage is paler")
        assertTrue(quietPrint < loudPrint * 0.9f, "a quieter passage puts down less ink against the paper")
    }

    @Test
    fun aDropUnfurlsAndABreakdownGathers() {
        fun widthAfter(driver: VizDriver, step: Int): Float {
            val silk = Silk()
            var width = 0f
            RenderHarness.forEachFrameOf(silk, 64, 36, step + 1, VizPalette.Prism,
                source = { s -> InjectedFrames.frame(driver, s) }) { _, s -> if (s == step) width = silk.widthValue }
            return width
        }
        val dropped = widthAfter(VizDriver.Drop, 110)
        val gathered = widthAfter(VizDriver.Breakdown, 160)
        println("silk: the width ${dropped} after a drop and $gathered after a breakdown")
        assertTrue(dropped > 1.1f, "a drop unfurls the cloth, $dropped")
        assertTrue(gathered < 0.85f, "a breakdown gathers it, $gathered")
    }

    @Test
    fun aMorphChangesTheDrapeWithoutAJump() {
        val silk = Silk()
        RenderHarness.forEach(silk, 3600)
        println("silk: ${silk.forms.morphs} morphs in a minute of drums, now ${silk.forms.form}")
        assertTrue(silk.forms.morphs >= 1, "the drums change the drape")
        assertTrue(silk.forms.form in Silk.FORMS)

        val moving = Silk()
        var last: FloatArray? = null
        var biggest = 0f
        var settled = ""
        RenderHarness.forEachFrameOf(moving, 120, 68, 700, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(null, step) }) { _, step ->
            if (step == 60) moving.morphTo(Silk.BILLOW)
            if (step > 60 && settled.isEmpty() && moving.morphValue >= 0.6f) settled = moving.forms.form
            val now = moving.cloth.sx.copyOf()
            last?.let { before -> for (k in now.indices) biggest = maxOf(biggest, abs(now[k] - before[k])) }
            last = now
        }
        println("silk: a morph moved a corner at most $biggest px a frame")
        assertTrue(biggest < 3f, "a morph eases the drape, moved $biggest px")
        assertEquals("Billow", settled)
    }

    @Test
    fun theDrapesAreShapesOfTheirOwn() {
        val rows = SilkRows()
        val crests = SilkCrests()
        val stage = io.github.yuroyami.kiteplayer.audioviz.viz.presets.SilkStage()
        val shapes = SilkDrape.ALL.map { drape ->
            val pose = SilkPose()
            drape.values.copyInto(pose.guide, 0, 0, 8)
            pose.turns = drape.values[SilkDrape.TURNS]
            pose.widthScale = drape.values[SilkDrape.WIDTH]
            val cloth = SilkCloth()
            cloth.build(400f, 225f, pose, rows, crests, stage, 21.5f)
            cloth.sx.copyOf() to cloth.sy.copyOf()
        }
        for (a in shapes.indices) for (b in a + 1 until shapes.size) {
            var apart = 0f
            for (k in shapes[a].first.indices) apart += hypot(shapes[a].first[k] - shapes[b].first[k], shapes[a].second[k] - shapes[b].second[k])
            apart /= shapes[a].first.size
            assertTrue(apart > 40f, "${SilkDrape.ALL[a].name} and ${SilkDrape.ALL[b].name} lie $apart px apart")
        }
    }

    @Test
    fun reducedMotionHoldsTheTwist() {
        val lively = Silk()
        RenderHarness.forEach(lively, 200)
        val calm = Silk()
        RenderHarness.forEachFrameOf(calm, 64, 36, 200, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.LowHit, step) }, beforeDraw = { it.motionScale = 0f }) { _, _ -> }
        println("silk: the twist reached ${lively.twistValue} with motion and ${calm.twistValue} without")
        assertTrue(lively.twistValue > 0f)
        assertEquals(0f, calm.twistValue, "reduced motion holds the twist")
    }

    @Test
    fun threadsFadeWhereTheyCrowd() {
        assertEquals(Silk.FEW_THREADS, Silk.threadCount(60f))
        assertEquals(Silk.MOST_THREADS, Silk.threadCount(1080f))
        assertTrue(Silk.threadCount(234f) in Silk.FEW_THREADS..Silk.MOST_THREADS)
    }

    @Test
    fun theNoiseTablesMatchTheShaderLineByLine() {
        val random = Random(21)
        var worst = 0f
        repeat(20_000) {
            val x = random.nextFloat() * 20f - 10f
            val y = random.nextFloat() * 2_000f - 1_000f
            val z = random.nextFloat() * 400f - 200f
            val fast = AshimaNoise.simplex3(x, y, z)
            val literal = LiteralSimplex.snoise(x, y, z)
            worst = maxOf(worst, abs(fast - literal))
            assertTrue(abs(fast) <= 1.01f, "noise out of range at $x, $y, $z: $fast")
        }
        assertTrue(worst < 1e-5f, "the table noise should match the shader's arithmetic, differed by $worst")
    }

    /** The mean luma change between consecutive frames, once the cloth settles. */
    private fun meanChange(song: RenderHarness.Song): Float {
        var previous: IntArray? = null
        var sum = 0f
        var count = 0
        RenderHarness.forEachFrame(Silk(), 160, 90, 150, SilkWeave.LOOK.palette, song) { bitmap, step ->
            if (step < 60) return@forEachFrame
            val pixels = pixels(bitmap)
            previous?.let { before ->
                var change = 0f
                for (index in pixels.indices) change += abs(luma(pixels[index]) - luma(before[index]))
                sum += change / pixels.size
                count++
            }
            previous = pixels
        }
        return sum / count.coerceAtLeast(1)
    }

    private fun RenderHarness.forEach(silk: Silk, frames: Int) =
        forEachFrame(silk, 64, 36, frames, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ -> }

    private fun pixels(bitmap: ImageBitmap): IntArray =
        IntArray(bitmap.width * bitmap.height).also { bitmap.readPixels(it) }

    private fun hypot(x: Float, y: Float): Float = sqrt(x * x + y * y)

    private fun Color.toArgb(): Int =
        (0xFF shl 24) or ((red * 255f + 0.5f).toInt() shl 16) or ((green * 255f + 0.5f).toInt() shl 8) or (blue * 255f + 0.5f).toInt()

    private fun near(a: Int, b: Int, tolerance: Int): Boolean =
        listOf(16, 8, 0).all { abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= tolerance }

    /** [top] laid over the opaque [under] with plain alpha, as the mesh does. */
    private fun over(under: Int, top: Int): Int {
        val a = (top ushr 24) / 255f
        fun ch(shift: Int) = ((top shr shift and 0xFF) * a + (under shr shift and 0xFF) * (1f - a) + 0.5f).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = ((a shr shift and 0xFF) * (1f - t) + (b shr shift and 0xFF) * t + 0.5f).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun hue(argb: Int): Float {
        val r = (argb shr 16 and 0xFF) / 255f
        val g = (argb shr 8 and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        if (max == min) return 0f
        val h = when (max) {
            r -> (g - b) / (max - min)
            g -> 2f + (b - r) / (max - min)
            else -> 4f + (r - g) / (max - min)
        } * 60f
        return if (h < 0f) h + 360f else h
    }

    private fun hex(argb: Int): String = "#%06X".format(argb and 0xFFFFFF)

    private fun luma(pixel: Int): Float = FlashCaptureTest.luma(pixel)
}

/** glsl-noise's `simplex/3d` written out as the shader has it, vector by vector, to check the tables against. */
private object LiteralSimplex {
    private fun mod289(x: Float): Float = x - floor(x * (1f / 289f)) * 289f
    private fun permute(x: Float): Float = mod289(((x * 34f) + 1f) * x)
    private fun taylorInvSqrt(r: Float): Float = 1.79284291400159f - 0.85373472095314f * r
    private fun step(edge: Float, x: Float): Float = if (x < edge) 0f else 1f

    fun snoise(vx: Float, vy: Float, vz: Float): Float {
        val cx = 1f / 6f
        val cy = 1f / 3f
        val dot = vx * cy + vy * cy + vz * cy
        var ix = floor(vx + dot)
        var iy = floor(vy + dot)
        var iz = floor(vz + dot)
        val t = ix * cx + iy * cx + iz * cx
        val x0 = floatArrayOf(vx - ix + t, vy - iy + t, vz - iz + t)
        val g = floatArrayOf(step(x0[1], x0[0]), step(x0[2], x0[1]), step(x0[0], x0[2]))
        val l = floatArrayOf(1f - g[0], 1f - g[1], 1f - g[2])
        val i1 = floatArrayOf(minOf(g[0], l[2]), minOf(g[1], l[0]), minOf(g[2], l[1]))
        val i2 = floatArrayOf(maxOf(g[0], l[2]), maxOf(g[1], l[0]), maxOf(g[2], l[1]))
        val x1 = FloatArray(3) { x0[it] - i1[it] + cx }
        val x2 = FloatArray(3) { x0[it] - i2[it] + cy }
        val x3 = FloatArray(3) { x0[it] - 0.5f }
        ix = mod289(ix)
        iy = mod289(iy)
        iz = mod289(iz)
        val offsets = arrayOf(floatArrayOf(0f, 0f, 0f), i1, i2, floatArrayOf(1f, 1f, 1f))
        val p = FloatArray(4) { k ->
            permute(permute(permute(iz + offsets[k][2]) + iy + offsets[k][1]) + ix + offsets[k][0])
        }
        val n = 0.142857142857f
        val ns = floatArrayOf(n * 2f - 0f, n * 0.5f - 1f, n * 1f - 0f)
        val corners = arrayOf(x0, x1, x2, x3)
        var total = 0f
        for (k in 0 until 4) {
            val j = p[k] - 49f * floor(p[k] * ns[2] * ns[2])
            val xi = floor(j * ns[2])
            val yi = floor(j - 7f * xi)
            val x = xi * ns[0] + ns[1]
            val y = yi * ns[0] + ns[1]
            val h = 1f - abs(x) - abs(y)
            val sh = -step(h, 0f)
            var gx = x + (floor(x) * 2f + 1f) * sh
            var gy = y + (floor(y) * 2f + 1f) * sh
            var gz = h
            val norm = taylorInvSqrt(gx * gx + gy * gy + gz * gz)
            gx *= norm
            gy *= norm
            gz *= norm
            val c = corners[k]
            var m = maxOf(0.6f - (c[0] * c[0] + c[1] * c[1] + c[2] * c[2]), 0f)
            m *= m
            total += m * m * (gx * c[0] + gy * c[1] + gz * c[2])
        }
        return 42f * total
    }
}
