package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSpec
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.Iris
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IrisAtlas
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IrisDrive
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IrisPaint
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IrisStroma
import io.github.yuroyami.kiteplayer.audioviz.viz.presets.IrisTissue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Iris: a round black pupil in dense fibre tissue. The pupil follows the bass and the low hits, the
 * tissue compresses round it, each group of bands owns a fixed sector, and a breakdown and a drop
 * move the warmth.
 */
class IrisTest {

    init { useSkiaGraphics() }

    /** Draws the tissue alone for [drive], in the Artist look unless [palette] says otherwise. */
    private fun tissue(
        drive: IrisDrive, width: Int = 320, height: Int = 180, low: Boolean = false,
        palette: VizPalette = IrisPaint.LOOK.palette, tissue: IrisTissue = IrisTissue(),
    ): IntArray {
        val paint = IrisPaint().apply { prepare(palette) }
        val bitmap = ImageBitmap(width, height)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
            drawRect(Color.Black)
            with(tissue) { drawTissue(paint, drive, low) }
        }
        return IntArray(width * height).also { bitmap.readPixels(it) }
    }

    private fun lit(pupil: Float = IrisStroma.PUPIL_REST) = IrisDrive().apply {
        this.pupil = pupil
        lift = 0.8f
        ambient = 0.1f
    }

    @Test
    fun thePupilIsExactlyRoundAndBlack() {
        for (pupil in listOf(IrisStroma.PUPIL_REST, 0.17f, IrisStroma.PUPIL_MOST)) {
            val pixels = tissue(lit(pupil))
            val radius = pupil * 180f
            val inside = pixels[90 * 320 + 160]
            var worst = 0f
            for (k in 0 until 128) {
                val angle = k * 2.0 * Math.PI / 128
                val c = cos(angle).toFloat()
                val s = sin(angle).toFloat()
                // Darkness all through the disc, one pixel in from its edge.
                var r = 0f
                while (r < radius - 1.5f) {
                    val pixel = pixels[(90f + s * r).toInt() * 320 + (160f + c * r).toInt()]
                    assertTrue(luma(pixel) < 10, "the pupil is dark at $r of $radius along $k, was ${hex(pixel)}")
                    r += 1f
                }
                // The first pixel that is not the pupil's black marks the edge.
                var edge = r
                while (edge < radius + 6f && close(pixels[(90f + s * edge).toInt() * 320 + (160f + c * edge).toInt()], inside)) edge += 0.25f
                worst = maxOf(worst, abs(edge - radius))
            }
            println("iris: pupil ${pupil * 2f} D across, largest radial error of its edge $worst px")
            assertTrue(worst < 1f + 1f, "the pupil's edge strays $worst px from a circle of $radius px")
        }
    }

    @Test
    fun theLipRoundThePupilIsDarkAndWarmWithNoCoolRing() {
        val pupil = 0.16f
        val pixels = tissue(lit(pupil))
        val radius = pupil * 180f
        var cool = 0
        for (k in 0 until 128) {
            val angle = k * 2.0 * Math.PI / 128
            for (step in 1..3) {
                val r = radius + step
                val pixel = pixels[(90f + sin(angle).toFloat() * r).toInt() * 320 + (160f + cos(angle).toFloat() * r).toInt()]
                if (blue(pixel) > red(pixel) + 2) cool++
                assertTrue(luma(pixel) < 60, "the lip is dark, ${hex(pixel)} at $step px out")
            }
        }
        assertEquals(0, cool, "no blue-grey ring round the pupil")
    }

    @Test
    fun theBassMovesThePupilAcrossAnOrdinaryRange() {
        // A knee at 0.56 held the pupil near its widest for any bass from 0.5 up.
        assertTrue(Iris.f(0.5f, Iris.BASS_FULL) < 0.7f)
        fun pupilAt(bass: Float): Float {
            val iris = Iris()
            RenderHarness.forEachFrameOf(iris, 160, 90, 30, VizPalette.Prism, source = { step ->
                val base = InjectedFrames.frame(null, step)
                SpectrumFrame(
                    ptsMicros = base.ptsMicros, bands = base.bands, peaks = base.peaks, scope = base.scope,
                    level = base.level, bass = bass, mid = base.mid, treble = base.treble, beat = 0f, pulse = 0f,
                    bandsRel = base.bandsRel, levelRel = base.levelRel, bassRel = bass, midRel = base.midRel,
                    trebleRel = base.trebleRel, energy = base.energy, density = base.density, mood = base.mood,
                    loudShort = base.loudShort, loudLong = base.loudLong, trend = base.trend,
                    generation = base.generation, hasTimestamp = true, events = base.events,
                )
            }) { _, _ -> }
            return iris.pupilDiameter
        }
        val half = pupilAt(0.5f)
        val loud = pupilAt(0.85f)
        println("iris: bass 0.5 gives a pupil of $half D, bass 0.85 gives $loud D")
        assertTrue(loud - half > 0.018f, "the bass widens the pupil past 0.5: $half to $loud")
    }

    @Test
    fun thePupilOpensOnALowHitAndRelaxesWithinAThirdOfASecond() {
        val iris = Iris()
        val kick = InjectedFrames.HIT_STEPS.first()
        var before = 0f
        var atHit = 0f
        var hitAtKick = 0f
        var later = 0f
        var hitLater = 0f
        RenderHarness.forEachFrameOf(iris, 160, 90, kick + 22, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(if (step == kick) VizDriver.LowHit else null, step) }) { _, step ->
            if (step == kick - 1) before = iris.pupilDiameter
            if (step == kick) { atHit = iris.pupilDiameter; hitAtKick = iris.hit }
            if (step == kick + 21) { later = iris.pupilDiameter; hitLater = iris.hit }
        }
        println("iris: pupil $before D before the kick, $atHit at it, $later 0.35 s later")
        assertTrue(before >= 0.25f - 1e-4f && before < 0.31f, "the rest is a quarter of D plus the bass, was $before")
        assertTrue(hitAtKick > 0.5f, "the hit lands at once, envelope $hitAtKick")
        assertEquals(before + 2f * IrisStroma.HIT_DILATION * hitAtKick, atHit, 0.012f)
        assertTrue(hitLater < hitAtKick * exp(-0.33f / Iris.HIT_TAU), "0.35 s later about 5 percent is left, $hitLater of $hitAtKick")
        assertTrue(later < atHit - 0.8f * (atHit - before), "the pupil has visibly relaxed: $later after $atHit")
        // The issue's peak: bass at its full scale and a full hit open the pupil to 0.45 D, and no further.
        assertEquals(0.45f, 2f * IrisStroma.pupilOf(1f, 1f, 1f), 1e-4f)
        assertEquals(0.45f, 2f * IrisStroma.pupilOf(1f, 1f, 1.4f), 1e-4f)
        assertEquals(0.25f, 2f * IrisStroma.pupilOf(0f, 0f, 1f), 1e-4f)
    }

    @Test
    fun reducedMotionLimitsTheDilation() {
        fun peak(motion: Float): Float {
            val iris = Iris()
            var most = 0f
            RenderHarness.forEachFrameOf(iris, 96, 54, 100, VizPalette.Prism,
                source = { InjectedFrames.frame(VizDriver.LowHit, it) }, beforeDraw = { it.motionScale = motion }) { _, _ ->
                most = maxOf(most, iris.pupilDiameter)
            }
            return most
        }
        val full = peak(1f)
        val calm = peak(0.2f)
        println("iris: peak pupil $full with full motion, $calm with reduced motion")
        assertTrue(calm < full - 0.03f, "reduced motion should open the pupil less: $calm against $full")
    }

    @Test
    fun theTissueCompressesMonotonicallyAndTheMapInvertsAtThePeak() {
        for (pupil in listOf(IrisStroma.PUPIL_REST, 0.18f, IrisStroma.PUPIL_MOST)) {
            assertEquals(pupil, IrisStroma.radiusOf(IrisStroma.PUPIL_REST, pupil), 1e-6f)
            var last = -1f
            var r0 = IrisStroma.PUPIL_REST
            while (r0 < 1.2f) {
                val r = IrisStroma.radiusOf(r0, pupil)
                assertTrue(r > last, "the map rises at $r0 for a pupil of $pupil")
                assertTrue(IrisStroma.slopeOf(r0, pupil) > 0.5f, "the slope stays positive at $r0")
                assertEquals(r0, IrisStroma.materialOf(r, pupil), 1e-4f, "the inverse at $r0 for a pupil of $pupil")
                if (r0 >= IrisStroma.COMPRESS_END) assertEquals(r0, r, 1e-6f, "the outer texture stays at $r0")
                last = r
                r0 += 0.003f
            }
        }
    }

    @Test
    fun theAtlasClosesFromOneTurnToZero() {
        val atlas = IrisStroma.atlas
        var seam = 0f
        var neighbour = 0f
        for (row in 0 until IrisAtlas.OUT) {
            val base = row * IrisAtlas.STRIDE
            for (field in listOf(atlas.density, atlas.relief, atlas.warm)) {
                assertEquals(field[base], field[base + IrisAtlas.AROUND], "the seam column copies the first at row $row")
                seam = maxOf(seam, abs(field[base] - field[base + IrisAtlas.AROUND - 1]))
                neighbour = maxOf(neighbour, abs(field[base + 1] - field[base + 2]))
            }
        }
        println("iris: largest step across the seam $seam, between two inner columns $neighbour")
        assertTrue(seam <= neighbour * 1.5f + 1e-3f, "the wrap from 1 to 0 is no seam: $seam against $neighbour")
        val r = atlas.rowOf(0.3f)
        assertEquals(atlas.read(atlas.density, 0f, r), atlas.read(atlas.density, 1f, r), 1e-5f)
    }

    @Test
    fun aSlowSweepOfOneBandMovesOnlyItsOwnSector() {
        val sector = 3
        val centre = IrisStroma.sectorCentre(sector)
        val half = (1f - IrisStroma.GAP) / IrisStroma.SECTORS * 0.5f
        var previous = FloatArray(0)
        for (step in 0..50) {
            val energy = step / 50f
            val mapped = FloatArray(1000) { IrisStroma.materialTurn(it / 1000f, if (IrisStroma.sectorOf(it / 1000f) == sector) energy else 0f) }
            for (i in mapped.indices) {
                val turn = i / 1000f
                val inSector = IrisStroma.sectorOf(turn) == sector
                if (!inSector) assertEquals(turn, mapped[i], 1e-6f, "outside the sector nothing moves at $turn")
                // The screen shows the material it reads, both ways.
                assertEquals(turn, IrisStroma.screenTurn(mapped[i], if (inSector) energy else 0f), 1e-4f)
                if (i > 0 && inSector && IrisStroma.sectorOf((i - 1) / 1000f) == sector) assertTrue(mapped[i] > mapped[i - 1], "the map rises at $turn")
                // A slow sweep moves the fibres a little at a time.
                if (previous.isNotEmpty()) assertTrue(abs(mapped[i] - previous[i]) < 0.002f, "a jump at $turn for energy $energy")
            }
            // The sector's ends stay where they are, and its middle closes up by 18 percent at full energy.
            assertEquals(centre - half + 1e-4f, IrisStroma.materialTurn(centre - half + 1e-4f, energy), 1e-4f)
            previous = mapped
        }
        val near = IrisStroma.materialTurn(centre + 0.001f, 1f) - centre
        assertEquals(0.001f * (1f + IrisStroma.NARROW), near, 1e-5f)
    }

    @Test
    fun aQuietGapKeepsTheTrebleAwayFromTheBass() {
        assertEquals(-1, IrisStroma.sectorOf(0f))
        assertEquals(-1, IrisStroma.sectorOf(0.999f))
        assertEquals(0, IrisStroma.sectorOf(IrisStroma.GAP * 0.5f + 0.001f))
        assertEquals(IrisStroma.SECTORS - 1, IrisStroma.sectorOf(1f - IrisStroma.GAP * 0.5f - 0.001f))
        for (sector in 0 until IrisStroma.SECTORS) {
            val centre = IrisStroma.sectorCentre(sector)
            assertEquals(sector, IrisStroma.sectorOf(centre))
            // The map never rotates: a sector's middle stays put at full energy.
            assertEquals(centre, IrisStroma.materialTurn(centre, 1f), 1e-6f)
        }
    }

    @Test
    fun theOuterGrainStaysWhenThePupilOpens() {
        val shared = IrisTissue()
        val rest = tissue(lit(IrisStroma.PUPIL_REST), tissue = shared)
        val open = tissue(lit(IrisStroma.PUPIL_MOST), tissue = shared)
        var outside = 0
        var moved = 0
        var inner = 0
        for (y in 0 until 180) for (x in 0 until 320) {
            val r = hypot(x + 0.5f - 160f, y + 0.5f - 90f) / 180f
            val index = y * 320 + x
            if (r > 0.75f) {
                outside++
                if (!close(rest[index], open[index], 3)) moved++
            } else if (r in 0.2f..0.4f && !close(rest[index], open[index], 12)) inner++
        }
        println("iris: $moved of $outside outer pixels and $inner inner pixels changed as the pupil opened")
        assertTrue(moved < outside / 200, "the outer texture stays: $moved of $outside moved")
        assertTrue(inner > 2_000, "the inner bundles compress: only $inner pixels moved")
    }

    @Test
    fun theSamePictureComesBackAfterAResize() {
        val shared = IrisTissue()
        val drive = lit(0.16f).apply { sector[2] = 0.7f }
        val first = tissue(drive, tissue = shared)
        tissue(drive, 300, 200, tissue = shared)
        val again = tissue(drive, tissue = shared)
        assertTrue(first.contentEquals(again), "a resize and back changes nothing")
    }

    @Test
    fun theTileAndTheFullMeshAgreeOnThePigmentWithOneSectorDriven() {
        val drive = lit(0.16f).apply { sector[4] = 1f }
        val full = blocks(tissue(drive, low = false))
        val tile = blocks(tissue(drive, low = true))
        var worst = 0
        for (k in full.indices) worst = maxOf(worst, abs(full[k] - tile[k]))
        println("iris: largest difference of a 20 px block between the full mesh and the tile: $worst")
        assertTrue(worst < 40, "the tile keeps the low-frequency pigment, the collar and the pupil: $worst")
        // The driven sector really changes the picture.
        val quiet = blocks(tissue(lit(0.16f), low = false))
        assertTrue(full.indices.any { abs(full[it] - quiet[it]) > 3 }, "one driven sector changes its own part of the iris")
    }

    @Test
    fun aBreakdownCoolsTheTissueAndADropSendsOneWarmFront() {
        val cooled = Iris()
        var before = 0f
        RenderHarness.forEachFrameOf(cooled, 160, 90, InjectedFrames.STRUCTURE_STEP + 60, VizPalette.Prism,
            source = { InjectedFrames.frame(VizDriver.Breakdown, it) }) { _, step ->
            if (step == InjectedFrames.STRUCTURE_STEP - 1) before = cooled.drive.warmth
        }
        println("iris: warmth ${before} before a breakdown and ${cooled.drive.warmth} a second after")
        assertEquals(1f, before)
        assertTrue(cooled.drive.warmth < 0.4f, "a breakdown pulls the warmth back, was ${cooled.drive.warmth}")

        val dropped = Iris()
        val fronts = ArrayList<Float>()
        RenderHarness.forEachFrameOf(dropped, 160, 90, InjectedFrames.STRUCTURE_STEP + 80, VizPalette.Prism,
            source = { InjectedFrames.frame(VizDriver.Drop, it) }) { _, step ->
            if (step >= InjectedFrames.STRUCTURE_STEP) fronts += dropped.drive.front
        }
        val running = fronts.takeWhile { it >= 0f }
        println("iris: the warm front ran for ${running.size} frames from ${running.firstOrNull()} to ${running.lastOrNull()}")
        assertTrue(running.size in 60..64, "one front over about 1.05 s, ran ${running.size} frames")
        assertTrue(running.zipWithNext().all { (a, b) -> b > a }, "the front only moves outward")
        assertTrue(running.first() < 0.16f && running.last() > 0.95f, "from 0.13 D to the far corner")
        assertTrue(fronts.drop(running.size).all { it < 0f }, "only one front")
    }

    @Test
    fun aMorphChangesTheCollarAndABirthRevealsABraid() {
        var most = 0f
        for (k in 0 until 720) {
            val turn = k / 720f
            most = maxOf(most, abs(IrisStroma.collarEdge(turn, 0f) - IrisStroma.collarEdge(turn, 1f)))
            val edge = IrisStroma.collarEdge(turn, k % 2f)
            assertTrue(edge >= IrisStroma.COLLAR - IrisStroma.COLLAR_SPAN - 1e-4f && edge <= IrisStroma.COLLAR + IrisStroma.COLLAR_SPAN + 1e-4f,
                "the collar stays at 0.28 plus or minus 0.055, was $edge")
        }
        assertTrue(most > 0.03f, "a morph moves the collar's corrugation, at most $most")

        val plain = tissue(lit(0.16f))
        val braided = tissue(lit(0.16f).apply { braid[0] = 1f })
        var changed = 0
        for (k in plain.indices) if (!close(plain[k], braided[k], 10)) changed++
        println("iris: a revealed braid changed $changed pixels")
        assertTrue(changed > 150, "a birth reveals a braided bundle, changed $changed pixels")

    }

    @Test
    fun noPigmentHoldsSaturatedRedInAnyPalette() {
        for (palette in VizPalette.entries + IrisPaint.LOOK.palette) {
            val paint = IrisPaint().apply { prepare(palette) }
            for (pigment in listOf(paint.crevice, paint.petrol, paint.copper, paint.gold, paint.lip, paint.ember)) {
                val sum = pigment[0] + pigment[1] + pigment[2]
                val share = if (sum > 0f) pigment[0] / sum else 0f
                assertTrue(share <= 0.76f, "${palette.name}: a pigment holds $share of its light in red")
            }
        }
    }

    @Test
    fun theArtistLookIsTheIssuesColours() {
        val look = IrisPaint.LOOK
        assertEquals(Color(0xFF050706), look.background)
        assertEquals(Color(0xFF225A59), look.low)
        assertEquals(Color(0xFFAE682F), look.mid)
        assertEquals(Color(0xFFF2BC64), look.high)
        assertEquals(look, Iris().artistLook)
        assertEquals(PostSpec.Off, Iris().post)
    }

    @Test
    fun drawsTheLivelySongWithInkAndNoBlowOut() {
        val iris = Iris()
        var ink = 0f
        var blown = 0f
        RenderHarness.forEachFrame(iris, 320, 200, 60, VizPalette.Prism, RenderHarness.Song.Lively) { bitmap, step ->
            if (step < 30) return@forEachFrame
            val pixels = IntArray(320 * 200).also { bitmap.readPixels(it) }
            ink = maxOf(ink, pixels.count { luma(it) > 24 } / pixels.size.toFloat())
            blown = maxOf(blown, pixels.count { red(it) > 245 && green(it) > 245 && blue(it) > 245 } / pixels.size.toFloat())
        }
        assertTrue(ink > 0.3f, "the tissue fills the view, had $ink")
        assertTrue(blown < 0.01f, "the shared light keeps every channel under white, had $blown")
    }

    @Test
    fun standsStillInSilenceAndMovesUnderMusic() {
        val silence = meanChange(RenderHarness.Song.Silence)
        val music = meanChange(RenderHarness.Song.Lively)
        println("Iris frame-to-frame change: silence $silence, music $music")
        assertTrue(silence < 0.0005f, "silence should hold the iris still, changed $silence")
        assertTrue(music > 0.001f, "music should move the iris, changed $music")
    }

    private fun meanChange(song: RenderHarness.Song): Float {
        var previous: IntArray? = null
        var change = 0f
        var counted = 0
        RenderHarness.forEachFrame(Iris(), 320, 200, 180, VizPalette.Prism, song) { bitmap, step ->
            val pixels = IntArray(320 * 200).also { bitmap.readPixels(it) }
            if (step >= 120) {
                previous?.let {
                    var sum = 0L
                    for (k in it.indices) sum += abs(red(it[k]) - red(pixels[k])) + abs(green(it[k]) - green(pixels[k])) + abs(blue(it[k]) - blue(pixels[k]))
                    change += sum / (pixels.size * 3f * 255f)
                    counted++
                }
            }
            previous = pixels
        }
        return change / counted.coerceAtLeast(1)
    }

    /** The mean luma of each 20 by 20 block. */
    private fun blocks(pixels: IntArray): IntArray = IntArray(16 * 9) { block ->
        val bx = block % 16 * 20
        val by = block / 16 * 20
        var sum = 0
        for (y in by until by + 20) for (x in bx until bx + 20) sum += luma(pixels[y * 320 + x])
        sum / 400
    }

    private fun close(a: Int, b: Int, tolerance: Int = 4): Boolean =
        abs(red(a) - red(b)) <= tolerance && abs(green(a) - green(b)) <= tolerance && abs(blue(a) - blue(b)) <= tolerance

    private fun red(pixel: Int): Int = pixel shr 16 and 0xFF
    private fun green(pixel: Int): Int = pixel shr 8 and 0xFF
    private fun blue(pixel: Int): Int = pixel and 0xFF
    private fun luma(pixel: Int): Int = (red(pixel) * 3 + green(pixel) * 6 + blue(pixel)) / 10
    private fun hex(pixel: Int): String = (pixel and 0xFFFFFF).toString(16).padStart(6, '0')
}
