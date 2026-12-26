package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.ui.graphics.toArgb
import io.github.yuroyami.kiteplayer.audioviz.viz.VizDriver
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.paletteFor
import io.github.yuroyami.kiteplayer.audioviz.viz.shader.Alchemy
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Alchemy keeps the signal in its field, changes drawer and flow with the music, and turns gold on a drop. */
class AlchemyTest {

    init { useSkiaGraphics() }

    @Test
    fun itPublishesItsFormAndChangesItOnTheDrumLoop() {
        val alchemy = Alchemy()
        val seen = LinkedHashSet<String>()
        RenderHarness.forEachFrame(alchemy, 96, 54, 7_200, VizPalette.Prism, RenderHarness.Song.Lively) { _, _ ->
            seen += alchemy.forms.form
        }
        println("alchemy: forms seen $seen, ${alchemy.forms.morphs} morphs, ${alchemy.forms.births} births")
        assertTrue(alchemy.forms.form.contains(" + "), "the form names its drawer and flow, had ${alchemy.forms.form}")
        assertTrue(seen.size >= 3, "two minutes of drums must show at least three forms, showed $seen")
        assertTrue(alchemy.forms.births >= 2, "two minutes of drums must birth at least twice")
    }

    @Test
    fun theFieldHoldsTheWaveformAMomentLater() {
        val playing = Alchemy()
        val silent = Alchemy()
        var inkAfterSilence = 1f
        var inkWhilePlaying = 0f
        RenderHarness.forEachFrame(playing, 96, 54, 600, VizPalette.Prism, RenderHarness.Song.Lively) { _, step ->
            if (step == 599) inkWhilePlaying = playing.fieldInkShare()
        }
        RenderHarness.forEachFrame(silent, 96, 54, 600, VizPalette.Prism, RenderHarness.Song.Silence) { _, step ->
            if (step == 599) inkAfterSilence = silent.fieldInkShare()
        }
        println("alchemy: ink share $inkWhilePlaying playing, $inkAfterSilence silent")
        assertTrue(inkWhilePlaying > 0.05f, "the field holds ink while music plays")
        assertTrue(inkAfterSilence < inkWhilePlaying, "silence writes nothing new")
    }

    @Test
    fun aKickPushesTheFieldOutward() {
        val plain = Alchemy()
        val kicked = Alchemy()
        var plainInk = 0f
        var kickedInk = 0f
        // The ring itself is drawn anew every frame in both runs, so the push shows in the ink it carries
        // outward: the ink's mean distance from the middle grows.
        RenderHarness.forEachFrameOf(plain, 96, 54, 70, VizPalette.Prism, source = { InjectedFrames.frame(null, it) }) { _, step ->
            if (step == 69) plainInk = plain.fieldMeanRadius()
        }
        RenderHarness.forEachFrameOf(kicked, 96, 54, 70, VizPalette.Prism, source = { InjectedFrames.frame(VizDriver.LowHit, it) }) { _, step ->
            if (step == 69) kickedInk = kicked.fieldMeanRadius()
        }
        println("alchemy: mean ink radius $plainInk plain, $kickedInk after a kick")
        assertTrue(kickedInk > plainInk, "the kick on step 66 must have pushed ink outward by step 69: $plainInk against $kickedInk")
    }

    @Test
    fun aDropTurnsTheInkGoldAndCoolsItBack() {
        val alchemy = Alchemy()
        var goldBefore = 0
        var goldAfterABeat = 0
        var spreadAtTheEnd = 1f
        val afterABeat = InjectedFrames.STRUCTURE_STEP + 120
        RenderHarness.forEachFrameOf(alchemy, 160, 90, 2_400, VizPalette.Prism,
            source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
            val pixels = IntArray(160 * 90)
            bitmap.readPixels(pixels)
            if (step == InjectedFrames.STRUCTURE_STEP - 2) goldBefore = goldPixels(pixels)
            if (step == afterABeat) goldAfterABeat = goldPixels(pixels)
            if (step == 2_399) spreadAtTheEnd = alchemy.goldSpread
        }
        println("alchemy: gold pixels $goldBefore before the drop, $goldAfterABeat a beat after it")
        assertEquals(0, goldBefore, "the ink is blue before the drop")
        assertTrue(goldAfterABeat > 160 * 90 / 50, "a beat after the drop the ink shows gold, had $goldAfterABeat pixels")
        assertEquals(0f, spreadAtTheEnd, "after the hold and the cooling the ink is blue again")
    }

    @Test
    fun aSnareStrikesAtMostTwoArcsASecond() {
        val alchemy = Alchemy()
        val struck = ArrayList<Int>()
        var last = 0
        RenderHarness.forEachFrame(alchemy, 160, 90, 600, VizPalette.Prism, RenderHarness.Song.Lively) { _, step ->
            if (alchemy.arcsStruck > last) struck += step
            last = alchemy.arcsStruck
        }
        assertTrue(struck.isNotEmpty(), "the drum loop's snares should strike at least one arc")
        for (index in struck.indices) {
            val inOneSecond = struck.count { it in struck[index] until struck[index] + 60 }
            assertTrue(inOneSecond <= 2, "no second may hold more than two arcs, found $inOneSecond from step ${struck[index]}")
        }
    }

    /**
     * Under Artist, Alchemy keeps the colours it showed under Prism before it had a look. Through the
     * real surface Prism leaned 20 degrees towards a sure key, and the look holds that turn.
     */
    @Test
    fun itsArtistLookShowsThePrismColours() {
        val look = paletteFor(VizPalette.Artist, Alchemy())
        assertTrue(look !== VizPalette.Prism, "Alchemy has a look of its own")
        // The look's stops pass through sRGB once, so a stop outside the screen's range moves a little.
        var rampGap = 0
        for (at in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
            val want = VizPalette.Prism.turned(Alchemy.LEAN_DEGREES).ramp(at).toArgb()
            val got = look.ramp(at).toArgb()
            for (shift in intArrayOf(16, 8, 0)) rampGap = maxOf(rampGap, abs((want shr shift and 0xFF) - (got shr shift and 0xFF)))
        }
        println("alchemy 1: the look's ramp is at most $rampGap levels from the leaned Prism ramp")
        assertTrue(rampGap <= 16, "the look's ramp follows the leaned Prism ramp, $rampGap levels apart")
        val prism = IntArray(96 * 54)
        val artist = IntArray(96 * 54)
        val prismDrawing = Alchemy()
        val artistDrawing = Alchemy()
        // The render harness does not lean a palette, so the reference is Prism with the lean applied.
        val leaned = VizPalette.Prism.turned(Alchemy.LEAN_DEGREES)
        RenderHarness.forEachFrame(prismDrawing, 96, 54, 240, leaned, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 239) bitmap.readPixels(prism)
        }
        RenderHarness.forEachFrame(artistDrawing, 96, 54, 240, VizPalette.Artist, RenderHarness.Song.Lively) { bitmap, step ->
            if (step == 239) bitmap.readPixels(artist)
        }
        var difference = 0L
        for (i in prism.indices) {
            for (shift in intArrayOf(16, 8, 0)) difference += abs((prism[i] shr shift and 0xFF) - (artist[i] shr shift and 0xFF))
        }
        val mean = difference.toFloat() / (prism.size * 3)
        println("alchemy 1: mean channel difference between leaned Prism and Artist $mean")
        // The turned stops lie partly outside sRGB, so the look's blends sit about 5 levels off (5.4 measured).
        assertTrue(mean < 7f, "the Artist picture matches the leaned Prism picture, mean channel difference $mean")
    }

    /** The ink, the live drawer and the gold hold no saturated red in any palette, Ember and Sunset included. */
    @Test
    fun noColourOfAnyPaletteHoldsSaturatedRed() {
        for (palette in VizPalette.entries + VizPalette.Artist) {
            var worst = 0f
            RenderHarness.forEachFrameOf(Alchemy(), 96, 54, InjectedFrames.STRUCTURE_STEP + 60, palette,
                source = { step -> InjectedFrames.frame(VizDriver.Drop, step) }) { bitmap, step ->
                if (step % 20 != 0) return@forEachFrameOf
                for (pixel in IntArray(96 * 54).also { bitmap.readPixels(it) }) {
                    if (luma(pixel) < 0.05f) continue
                    worst = maxOf(worst, redShare(pixel))
                }
            }
            println("alchemy 1: ${palette.name} red share at most $worst")
            assertTrue(worst <= 0.75f, "${palette.name}: red share $worst")
        }
    }

    private fun luma(pixel: Int): Float =
        (0.2126f * (pixel shr 16 and 0xFF) + 0.7152f * (pixel shr 8 and 0xFF) + 0.0722f * (pixel and 0xFF)) / 255f

    private fun redShare(pixel: Int): Float {
        fun linear(c: Int): Float = (c / 255f).pow(2.2f)
        val r = linear(pixel shr 16 and 0xFF)
        val sum = r + linear(pixel shr 8 and 0xFF) + linear(pixel and 0xFF)
        return if (sum > 0f) r / sum else 0f
    }

    /** Pixels whose red leads their green, and their blue by a clear margin: gold, amber, orange. */
    private fun goldPixels(pixels: IntArray): Int = pixels.count {
        val r = it shr 16 and 0xFF
        val g = it shr 8 and 0xFF
        val b = it and 0xFF
        r > 120 && r > g && r > b + 60
    }

    /** Every line of a form is stroked sharp on top of its ink, not the last one alone (#1245). Form 4 is Twin. */
    @Test
    fun bothHalvesOfTheTwinAreStroked() {
        for (second in listOf(false, true)) {
            val alchemy = Alchemy()
            val drawer = Alchemy::class.java.getDeclaredField("drawer").also { it.isAccessible = true }
            val gene = Alchemy::class.java.getDeclaredField("twoDrawers").also { it.isAccessible = true }.get(alchemy)
            val value = gene.javaClass.getDeclaredField("value").also { it.isAccessible = true }
            var left = 0
            var right = 0
            RenderHarness.forEachFrameOf(alchemy, 320, 180, 40, VizPalette.Prism, source = { InjectedFrames.frame(null, it) },
                beforeDraw = { drawer.setInt(alchemy, 4); value.setInt(gene, if (second) 1 else 0) }) { bitmap, step ->
                if (step == 39) {
                    val pixels = IntArray(320 * 180)
                    bitmap.readPixels(pixels)
                    // Each ring's own outer side, which nothing else crosses. No beat plays, so the line rests.
                    for (y in 40 until 140) for (x in 0 until 320) {
                        val pixel = pixels[y * 320 + x]
                        val light = (pixel shr 16 and 0xFF) + (pixel shr 8 and 0xFF) + (pixel and 0xFF)
                        if (light > 210) if (x < 160) left++ else right++
                    }
                }
            }
            println("alchemy: bright pixels $left left and $right right, second drawer $second")
            assertEquals("Twin", alchemy.drawerName)
            assertTrue(minOf(left, right) > 60 && minOf(left, right) >= 0.75f * maxOf(left, right),
                "both rings are sharp: $left bright pixels left, $right right, second drawer $second")
        }
    }
}
