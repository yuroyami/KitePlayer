package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueRegion
import io.github.yuroyami.kiteplayer.subtitle.CueStacking
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.CueWrap
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The AWT rasterizer proved with real text: a cue becomes pixels, the pixels obey [RgbaBitmap]'s
 * PREMULTIPLIED contract, and the placement lands where the Android and Apple arithmetic puts it.
 * Placement equality across backends is BY CONSTRUCTION (the same code, mirrored); these arms
 * hold the desktop half to it.
 */
class DesktopSubtitleRasterizerTest {

    private fun cue(
        text: String,
        alignment: CueAlignment = CueAlignment.BottomCenter,
        style: CueStyle = CueStyle(),
        layout: CueLayout = CueLayout(alignment = alignment),
    ) = SubtitleCue.Text(
        startMicros = 0,
        endMicros = 1_000_000,
        spans = listOf(StyledSpan(text, style)),
        layout = layout,
    )

    /**
     * The default [CueStyle] draws a one pixel drop shadow, so every default-styled bitmap is one
     * pixel wider and taller than the text inside it. Placement still measures the TEXT box, which
     * is why the numbers below subtract this rather than shifting.
     */
    private val shadowPad = 1

    /** Half of the default outline, which stands outside the text on each side (#1354). */
    private val outlineRoom = 1

    private fun rasterize(
        vararg cues: SubtitleCue,
        width: Int = 640,
        height: Int = 360,
        fontScale: Float = 1f,
        position: Float = 1f,
    ) = DesktopSubtitleRasterizer().rasterize(cues.toList(), width, height, fontScale, position)

    /** A picture of a WebVTT region of three rows while a fourth line arrives (#1641). */
    @Test
    fun aFourthLineScrollsTheFirstOutOfItsRegion() {
        val region = CueRegion(
            "v", left = 0.1f, top = 0.72f, width = 0.8f, height = 0.18f,
            displayAlign = CueDisplayAlign.After, lines = 3, anchorY = 1f, scrollsUp = true,
        )
        // The same letters in each line, because the ink of one digit starts higher than that of another.
        val lines = listOf("gjpqy", "jpqyg", "pqygj", "qygjp")
        fun line(at: Int, rise: Float = 1f) = SubtitleCue.Text(
            at.toLong(), 9, listOf(StyledSpan(lines[at - 1], CueStyle(outlineWidthPx = 0f, shadowOffsetPx = 0f))),
            CueLayout(region = region, regionRise = rise),
        )
        for (scale in listOf(1f, 1.5f)) {
            /** The rows of pixels that hold ink, over the whole picture. */
            fun ink(rise: Float?): List<Int> = rasterize(
                *listOfNotNull(line(1), line(2), line(3), rise?.let { line(4, it) }).toTypedArray(),
                width = 1280, height = 720, fontScale = scale,
            ).flatMap { image ->
                (0 until image.bitmap.height).filter { y -> (0 until image.bitmap.width).any { x -> image.bitmap.pixels[(y * image.bitmap.width + x) * 4 + 3].toInt() != 0 } }.map { it + image.y }
            }.distinct().sorted()
            val three = ink(null)
            val row = (three.last() - three.first()) / 3
            assertTrue(three.last() < 648, "the region ends 90 percent down")
            assertEquals(three, ink(0f), "a line under the edge changes nothing")
            // The descenders of the first line are gone with it, and the same three rows are full.
            assertEquals(three, ink(1f), "at scale $scale")
            val half = ink(0.5f)
            assertTrue(half != three && half.first() >= three.first() - row / 2 && half.last() < 648, "halfway: $half")
        }
    }

    // ── the alpha contract ─────────────────────────────────────────

    /**
     * [RgbaBitmap] says PREMULTIPLIED, and both shipped rasterizers produce exactly that (Android
     * copies an ARGB_8888 bitmap, Apple draws into a kCGImageAlphaPremultipliedLast context).
     * Half-transparent white therefore lands as (128, 128, 128, 128) and NOT (255, 255, 255, 128):
     * a straight-alpha producer here would be premultiplied a second time downstream and the text
     * would go grey.
     */
    @Test
    fun `a half transparent cue emits premultiplied pixels, not straight ones`() {
        val image = rasterize(
            cue(
                "MMMM",
                // No shadow: this arm measures the FILL's alpha, and a 50% shadow under 50%
                // white composites to 75%, which is a second source of alpha and not the point.
                style = CueStyle(
                    fontSizePx = 96f,
                    primaryColor = 0x80FFFFFF.toInt(),
                    outlineWidthPx = 0f,
                    shadowOffsetPx = 0f,
                ),
            ),
        ).single()
        val pixels = image.bitmap.pixels
        var strongest = 0
        var strongestIndex = -1
        for (index in pixels.indices step 4) {
            val a = pixels[index + 3].toInt() and 0xFF
            if (a > strongest) { strongest = a; strongestIndex = index }
        }
        assertTrue(strongestIndex >= 0 && strongest > 100, "the cue did not draw (peak alpha $strongest)")
        val r = pixels[strongestIndex].toInt() and 0xFF
        val g = pixels[strongestIndex + 1].toInt() and 0xFF
        val b = pixels[strongestIndex + 2].toInt() and 0xFF
        assertTrue(strongest in 120..136, "50% white must keep its alpha, got $strongest")
        assertTrue(
            r <= strongest + 2 && g <= strongest + 2 && b <= strongest + 2,
            "premultiplied means colour can never exceed alpha; got r=$r g=$g b=$b a=$strongest",
        )
        assertTrue(r >= strongest - 4, "and white at 50% must reach its alpha; got r=$r a=$strongest")
    }

    @Test
    fun `an opaque cue keeps its full colour`() {
        val image = rasterize(
            cue(
                "MMMM",
                style = CueStyle(fontSizePx = 96f, primaryColor = 0xFFFFFFFF.toInt(), outlineWidthPx = 0f),
            ),
        ).single()
        val pixels = image.bitmap.pixels
        var opaqueWhite = 0
        for (index in pixels.indices step 4) {
            val r = pixels[index].toInt() and 0xFF
            val a = pixels[index + 3].toInt() and 0xFF
            if (a == 255 && r == 255) opaqueWhite++
        }
        assertTrue(opaqueWhite > 20, "opaque white text must stay 255 at full alpha, found $opaqueWhite pixels")
    }

    @Test
    fun `no pixel ever carries more colour than alpha`() {
        val image = rasterize(
            cue("Hello from KitePlayer", style = CueStyle(primaryColor = 0xFFFFFFFF.toInt())),
        ).single()
        val pixels = image.bitmap.pixels
        for (index in pixels.indices step 4) {
            val a = pixels[index + 3].toInt() and 0xFF
            val r = pixels[index].toInt() and 0xFF
            val g = pixels[index + 1].toInt() and 0xFF
            val b = pixels[index + 2].toInt() and 0xFF
            assertTrue(
                r <= a && g <= a && b <= a,
                "pixel ${index / 4} is r=$r g=$g b=$b over a=$a; that is straight alpha, not premultiplied",
            )
        }
    }

    // ── geometry ────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a cue becomes pixels at the bottom centre of the safe area`() {
        val image = rasterize(cue("Hello from KitePlayer")).single()
        assertTrue(image.bitmap.width > 0 && image.bitmap.height > 0, "the cue rasterised to nothing")

        var drawn = 0
        val pixels = image.bitmap.pixels
        for (index in 3 until pixels.size step 4) {
            if ((pixels[index].toInt() and 0xFF) > 0) drawn++
        }
        assertTrue(drawn > 50, "the bitmap has $drawn non-transparent pixels; text did not draw")

        // The safe width is the viewport minus both margins, exactly like Android's StaticLayout.
        assertEquals(
            576 + shadowPad + 2 * outlineRoom,
            image.bitmap.width,
            "an unpositioned cue's bitmap is the whole safe width, plus room for the outline and the shadow",
        )
        // Bottom centre, the Android arithmetic verbatim: y = height - margin - textHeight.
        assertEquals(
            360 - (360 * 0.05f).toInt() - (image.bitmap.height - shadowPad),
            image.y,
            "not at the bottom margin",
        )
        assertEquals((640 - (image.bitmap.width - shadowPad)) / 2, image.x, "not horizontally centred")
        assertEquals(image.bitmap.width * image.bitmap.height * 4, image.bitmap.pixels.size, "RGBA8888, no padding")
    }

    @Test
    fun `long text wraps inside the safe width instead of overflowing it`() {
        val one = rasterize(cue("Hello")).single()
        val many = rasterize(
            cue("Hello from KitePlayer, this line is long enough that AWT has to break it into several lines"),
        ).single()
        assertEquals(
            576 + shadowPad + 2 * outlineRoom,
            many.bitmap.width,
            "wrapping must never widen the bitmap past the safe width",
        )
        assertTrue(many.bitmap.height > one.bitmap.height, "a wrapped cue must be taller than a single line")
    }

    @Test
    fun `two bottom cues stack upward`() {
        val images = rasterize(cue("first"), cue("second"))
        assertEquals(2, images.size)
        assertTrue(
            images[1].y + images[1].bitmap.height <= images[0].y,
            "the second cue (y=${images[1].y}) does not stack above the first (y=${images[0].y})",
        )
    }

    @Test
    fun `the sub position lifts the implicit stack by the viewport fraction`() {
        val bottom = rasterize(cue("line")).single()
        val lifted = rasterize(cue("line"), position = 0.5f).single()
        assertEquals(bottom.y - 180, lifted.y, "sub-pos 0.5 must lift the stack by half the height")
        assertEquals(bottom.x, lifted.x, "and never touch the horizontal")
    }

    @Test
    fun `a top aligned cue sits at the top margin and a middle one is centred`() {
        val top = rasterize(cue("top", alignment = CueAlignment.TopCenter)).single()
        assertEquals((360 * 0.05f).toInt(), top.y)
        val middle = rasterize(cue("mid", alignment = CueAlignment.MiddleCenter)).single()
        assertEquals((360 - (middle.bitmap.height - shadowPad)) / 2, middle.y)
        val left = rasterize(cue("left", alignment = CueAlignment.BottomLeft)).single()
        assertEquals((640 * 0.05f).toInt() - outlineRoom, left.x)
    }

    // An authored \pos is an ANCHOR oriented by the alignment, and the bitmap of a
    // positioned cue is its own text extent, not the whole safe width.
    @Test
    fun `a positioned cue's bitmap is its text extent, anchored on the authored point`() {
        val image = rasterize(
            cue(
                "pos",
                layout = CueLayout(
                    alignment = CueAlignment.BottomCenter,
                    positionX = 0.5f,
                    positionY = 0.5f,
                ),
            ),
        ).single()
        assertTrue(image.bitmap.width < 576, "a positioned cue must not carry the whole safe width")
        // The shadow pad lies outside the text extent, as in the vertical check below (#877).
        assertEquals(320 - (image.bitmap.width - shadowPad) / 2, image.x,"an \\an2 anchor centres the extent on the point")
        assertEquals(
            180 - (image.bitmap.height - shadowPad),
            image.y,
            "an \\an2 anchor puts the BOTTOM of the text on the point",
        )
    }

    @Test
    fun `the outline colour appears beside the fill`() {
        val image = rasterize(
            cue(
                "O",
                style = CueStyle(
                    fontSizePx = 96f,
                    primaryColor = 0xFFFF0000.toInt(),
                    outlineColor = 0xFF00FF00.toInt(),
                    outlineWidthPx = 3f,
                ),
            ),
        ).single()
        val pixels = image.bitmap.pixels
        var redish = 0
        var greenish = 0
        for (index in pixels.indices step 4) {
            val r = pixels[index].toInt() and 0xFF
            val g = pixels[index + 1].toInt() and 0xFF
            val a = pixels[index + 3].toInt() and 0xFF
            if (a > 200) {
                if (r > 150 && g < 100) redish++
                if (g > 150 && r < 100) greenish++
            }
        }
        assertTrue(redish > 5, "no red fill pixels found ($redish)")
        assertTrue(greenish > 5, "no green outline pixels found ($greenish)")
    }

    /** The default outline was a fine wire that nobody could read over snow (#1866). */
    @Test
    fun theDefaultStyleCanBeReadOverWhite() {
        val image = rasterize(cue("The snow is white"), width = 1920, height = 1080).single().bitmap
        var dark = 0
        var light = 0
        for (at in 0 until image.width * image.height) {
            val alpha = image.pixels[at * 4 + 3].toInt() and 0xFF
            // Premultiplied over plain white.
            val shown = (image.pixels[at * 4].toInt() and 0xFF) + 255 - alpha
            if (shown < 64) dark++ else if (alpha > 200 && shown > 200) light++
        }
        assertTrue(dark > light * 2 / 5, "$dark dark pixels around $light light ones")
    }

    @Test
    fun `font scale grows the glyphs`() {
        val small = rasterize(cue("scale")).single()
        val big = rasterize(cue("scale"), fontScale = 2f).single()
        assertTrue(big.bitmap.height > small.bitmap.height, "fontScale 2 must produce taller text")
    }

    // ── the pass-through and refusal arms ───────────────────────────────────────────────────

    @Test
    fun `bitmap cues are placed and scaled, never re-rasterised`() {
        val pixels = ByteArray(4 * 4 * 4) { 0x7F }
        val region = BitmapRegion(
            x = 100, y = 50, width = 4, height = 4,
            canvasWidth = 320, canvasHeight = 180,
            bitmap = RgbaBitmap(4, 4, pixels),
        )
        val image = rasterize(SubtitleCue.Bitmap(0, 1_000_000, listOf(region))).single()
        assertEquals(200, image.x, "authored x scales from the 320-wide canvas to the 640-wide viewport")
        assertEquals(100, image.y, "authored y scales from the 180-tall canvas to the 360-tall viewport")
        assertEquals(8, image.bitmap.width, "the extent scales with the origin")
        assertEquals(8, image.bitmap.height, "the extent scales with the origin")
        val authored = region.copy(canvasWidth = 640, canvasHeight = 360)
        val same = rasterize(SubtitleCue.Bitmap(0, 1_000_000, listOf(authored))).single()
        assertTrue(same.bitmap.pixels === pixels, "at the authored size the pixels pass through untouched")
    }

    @Test
    fun `an empty viewport or an empty cue produces nothing`() {
        assertTrue(rasterize(cue("x"), width = 0).isEmpty())
        assertTrue(rasterize(cue("x"), height = 0).isEmpty())
        assertTrue(rasterize(cue("")).isEmpty())
    }
    /**
     * A cue the author PLACED must not consume space in the stack it never stood in.
     *
     * The implicit bottom stack is a running offset: each bottom cue rasterized pushes the next one
     * up by its own height plus the gap. A cue carrying an explicit `positionY` is laid out from
     * that fraction instead and never reads the offset, but it was still ADDING to it, so an
     * authored caption anywhere on screen silently shoved every later ordinary subtitle upward by
     * its height. The taller the placed cue, the further the shove.
     */
    @Test
    fun `a positioned cue does not consume implicit stacking space`() {
        val alone = rasterize(cue("ordinary")).single()

        val placed = cue(
            "placed up here",
            layout = CueLayout(
                alignment = CueAlignment.BottomCenter,
                positionX = 0.5f,
                positionY = 0.2f,
            ),
        )
        val images = rasterize(placed, cue("ordinary"))
        assertEquals(2, images.size)

        assertEquals(
            alone.y,
            images[1].y,
            "the ordinary cue must sit where it would have sat with no placed cue present",
        )
    }

    /**
     * ASS `Collisions: Reverse`: the LAST cue takes the bottom and the earlier ones move up, so
     * a block of overlapping cues reads top down.
     */
    @Test
    fun `reverse stacking puts the last cue at the bottom`() {
        fun stacked(mode: CueStacking) = rasterize(
            SubtitleCue.Text(
                startMicros = 0,
                endMicros = 1_000_000,
                spans = listOf(StyledSpan("first", CueStyle())),
                layout = CueLayout(alignment = CueAlignment.BottomCenter, stacking = mode),
            ),
            SubtitleCue.Text(
                startMicros = 0,
                endMicros = 1_000_000,
                spans = listOf(StyledSpan("second", CueStyle())),
                layout = CueLayout(alignment = CueAlignment.BottomCenter, stacking = mode),
            ),
        )

        val normal = stacked(CueStacking.FirstAtBottom)
        assertEquals(2, normal.size)
        assertTrue(normal[1].y < normal[0].y, "normally the first cue keeps the bottom")

        val reverse = stacked(CueStacking.LastAtBottom)
        assertEquals(2, reverse.size, "the images must still come back in the caller's order")
        assertTrue(
            reverse[0].y < reverse[1].y,
            "reversed, the LAST cue takes the bottom: got y=${reverse[0].y} and y=${reverse[1].y}",
        )
        // The two cues swap places and nothing else moves: the bottom one lands where the
        // bottom one landed before.
        assertEquals(normal[0].y, reverse[1].y, "the bottom slot must be the same slot")
        assertEquals(normal[1].y, reverse[0].y, "and so must the one above it")
    }

    /** The stack itself still works: two ordinary bottom cues DO stack. */
    @Test
    fun `two ordinary bottom cues still stack`() {
        val alone = rasterize(cue("first")).single()
        val images = rasterize(cue("first"), cue("second"))
        assertEquals(2, images.size)
        assertEquals(alone.y, images[0].y, "the first cue is unmoved")
        assertTrue(
            images[1].y < images[0].y,
            "the second cue (y=${images[1].y}) must sit above the first (y=${images[0].y})",
        )
    }

    /**
     * A placed cue is still PLACED, which is the other half of the contract.
     *
     * Without this, deleting the whole positioned branch would satisfy the row above.
     */
    @Test
    fun `a positioned cue is still laid out from its own fraction`() {
        val placed = cue(
            "placed",
            layout = CueLayout(
                alignment = CueAlignment.BottomCenter,
                positionX = 0.5f,
                positionY = 0.2f,
            ),
        )
        val withNeighbour = rasterize(cue("ordinary"), placed)[1]
        val onItsOwn = rasterize(placed).single()
        assertEquals(onItsOwn.y, withNeighbour.y, "a placed cue never moves with the stack either")
        assertEquals((360 * 0.2f).toInt() - (onItsOwn.bitmap.height - shadowPad), onItsOwn.y)
    }

    /*
     * The arms below pin what CueStyle's KDoc PROMISES per span. They are contract tests,
     * not aspiration tests. If one goes red because the promise changed, the KDoc table in
     * SubtitleCue.kt is what needs updating; the assertion is only here so the documentation and
     * the pixels cannot drift apart in silence.
     */

    private fun spans(vararg parts: Pair<String, CueStyle>) = SubtitleCue.Text(
        startMicros = 0,
        endMicros = 1_000_000,
        spans = parts.map { (text, style) -> StyledSpan(text, style) },
        layout = CueLayout(alignment = CueAlignment.BottomCenter),
    )

    @Test
    fun `the shadow is drawn in its own colour`() {
        val image = rasterize(
            cue(
                "O",
                style = CueStyle(
                    fontSizePx = 96f,
                    primaryColor = 0xFFFFFFFF.toInt(),
                    outlineColor = 0xFF000000.toInt(),
                    shadowColor = 0xFFFF0000.toInt(),
                    shadowOffsetPx = 8f,
                ),
            ),
        ).single()
        var red = 0
        val pixels = image.bitmap.pixels
        for (index in pixels.indices step 4) {
            val r = pixels[index].toInt() and 0xFF
            val g = pixels[index + 1].toInt() and 0xFF
            val a = pixels[index + 3].toInt() and 0xFF
            if (a > 200 && r > 150 && g < 100) red++
        }
        assertTrue(red > 20, "the shadow did not draw: only $red shadow-coloured pixels")
    }

    @Test
    fun `a shadow grows the bitmap and leaves the text where it was`() {
        val none = rasterize(cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))).single()
        val shadowed = rasterize(cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowOffsetPx = 8f))).single()
        assertEquals(none.bitmap.width + 8, shadowed.bitmap.width, "the bitmap must grow by the offset")
        assertEquals(none.bitmap.height + 8, shadowed.bitmap.height, "on both axes")
        // The shadow falls down and right, so the text box does not move at all: the extra pixels
        // hang off the bottom-right corner.
        assertEquals(none.x, shadowed.x, "a shadow must not move the text sideways")
        assertEquals(none.y, shadowed.y, "a shadow must not move the text up or down")
    }

    @Test
    fun `a shadow that reaches up and left moves the bitmap instead of the text`() {
        val none = rasterize(cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))).single()
        val behind = rasterize(cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowOffsetPx = -8f))).single()
        assertEquals(none.bitmap.width + 8, behind.bitmap.width)
        // Now the extra pixels are on the top-left, so the bitmap starts 8 earlier and the text
        // inside it still lands on the same spot.
        assertEquals(none.x - 8, behind.x, "the bitmap must start where the shadow does")
        assertEquals(none.y - 8, behind.y)
    }

    @Test
    fun `a transparent shadow costs nothing`() {
        val off = rasterize(cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))).single()
        val invisible = rasterize(
            cue("shadowed", style = CueStyle(fontSizePx = 20f, shadowColor = 0x00FF0000, shadowOffsetPx = 8f)),
        ).single()
        assertEquals(off.bitmap.width, invisible.bitmap.width, "a shadow nobody can see must not grow the bitmap")
        assertTrue(
            off.bitmap.pixels.contentEquals(invisible.bitmap.pixels),
            "and must not change a pixel",
        )
    }

    @Test
    fun `each span keeps its own size`() {
        val mixed = rasterize(
            spans("aa" to CueStyle(fontSizePx = 12f), "bb" to CueStyle(fontSizePx = 48f)),
        ).single()
        val bothSmall = rasterize(
            spans("aa" to CueStyle(fontSizePx = 12f), "bb" to CueStyle(fontSizePx = 12f)),
        ).single()
        val bothBig = rasterize(
            spans("aa" to CueStyle(fontSizePx = 48f), "bb" to CueStyle(fontSizePx = 48f)),
        ).single()
        assertFalse(
            mixed.bitmap.pixels.contentEquals(bothSmall.bitmap.pixels),
            "the second span's 48px must not be flattened to the first span's 12px",
        )
        // The tall span sets the line, so a cue holding one is as tall as a cue that is all
        // that size; a cue of only small text is shorter.
        assertEquals(bothBig.bitmap.height, mixed.bitmap.height, "the tallest span must set the line height")
        assertTrue(bothSmall.bitmap.height < mixed.bitmap.height, "and 12px alone must be shorter")
    }

    @Test
    fun `each span keeps its own outline`() {
        val mixed = rasterize(
            spans("aa" to CueStyle(outlineWidthPx = 0f), "bb" to CueStyle(outlineWidthPx = 9f)),
        ).single()
        val uniform = rasterize(
            spans("aa" to CueStyle(outlineWidthPx = 0f), "bb" to CueStyle(outlineWidthPx = 0f)),
        ).single()
        assertFalse(
            mixed.bitmap.pixels.contentEquals(uniform.bitmap.pixels),
            "the second span's 9px outline must draw, so these two cues must differ",
        )
    }

    @Test
    fun `two spans draw their two outline colours`() {
        val image = rasterize(
            spans(
                "OO" to CueStyle(
                    fontSizePx = 96f,
                    primaryColor = 0xFF808080.toInt(),
                    outlineColor = 0xFF00FF00.toInt(),
                    outlineWidthPx = 4f,
                    shadowOffsetPx = 0f,
                ),
                "OO" to CueStyle(
                    fontSizePx = 96f,
                    primaryColor = 0xFF808080.toInt(),
                    outlineColor = 0xFF0000FF.toInt(),
                    outlineWidthPx = 4f,
                    shadowOffsetPx = 0f,
                ),
            ),
        ).single()
        var green = 0
        var blue = 0
        val pixels = image.bitmap.pixels
        for (index in pixels.indices step 4) {
            val r = pixels[index].toInt() and 0xFF
            val g = pixels[index + 1].toInt() and 0xFF
            val b = pixels[index + 2].toInt() and 0xFF
            val a = pixels[index + 3].toInt() and 0xFF
            if (a > 200 && g > 150 && r < 100 && b < 100) green++
            if (a > 200 && b > 150 && r < 100 && g < 100) blue++
        }
        assertTrue(green > 20, "the first span's green outline is missing ($green pixels)")
        assertTrue(blue > 20, "the second span's blue outline is missing ($blue pixels)")
    }

    /** A cue that greedy-wraps onto two very uneven lines, which is what balancing is for. */
    private val LOPSIDED = "a subtitle long enough that the safe width forces it onto more than one line"

    private fun withWrap(mode: CueWrap, text: String = LOPSIDED, width: Int = 640) = rasterize(
        SubtitleCue.Text(
            startMicros = 0,
            endMicros = 1_000_000,
            spans = listOf(StyledSpan(text, CueStyle())),
            layout = CueLayout(alignment = CueAlignment.BottomCenter, wrap = mode),
        ),
        width = width,
    ).single()

    @Test
    fun `Never keeps a long cue on one line`() {
        val never = withWrap(CueWrap.Never)
        val greedy = withWrap(CueWrap.None)
        assertTrue(
            never.bitmap.height < greedy.bitmap.height,
            "Never must not break, so it must be shorter than the wrapped cue: " +
                "${never.bitmap.height} vs ${greedy.bitmap.height}",
        )
    }

    @Test
    fun `Never widens the bitmap to the viewport rather than clipping at the safe width`() {
        val never = withWrap(CueWrap.Never)
        assertTrue(
            never.bitmap.width > (640 * 0.9).toInt(),
            "the one long line is wider than the safe area, so the bitmap must grow past it, " +
                "was ${never.bitmap.width}",
        )
        assertTrue(
            never.bitmap.width <= 640 + shadowPad + 2 * outlineRoom,
            "and must stop at the viewport, was ${never.bitmap.width}",
        )
    }

    @Test
    fun `Balanced keeps the line count and evens the lines out`() {
        val greedy = withWrap(CueWrap.None)
        val balanced = withWrap(CueWrap.Balanced)
        assertEquals(
            greedy.bitmap.height,
            balanced.bitmap.height,
            "balancing must not add or remove a line, only move the break",
        )
        assertFalse(
            greedy.bitmap.pixels.contentEquals(balanced.bitmap.pixels),
            "and it must actually move it: these two cues rendered identically",
        )
    }

    @Test
    fun `a cue that fits on one line renders the same whatever the wrap mode says`() {
        val short = "short"
        val balanced = withWrap(CueWrap.Balanced, short)
        for (mode in listOf(CueWrap.None, CueWrap.Never)) {
            assertTrue(
                balanced.bitmap.pixels.contentEquals(withWrap(mode, short).bitmap.pixels),
                "nothing to break, so $mode must render like Balanced",
            )
        }
    }

    // ── the background box ──────────────────────────────────────────────────────────────────

    /**
     * The viewer's box: an opaque red rectangle behind the glyphs, padded past them, under the
     * text. Proven by pixels: the corner of the padded box is pure red (no glyph reaches it),
     * the glyph pixels stay the text colour, and the bitmap grew by the padding so the box is
     * never clipped.
     */
    @Test
    fun `a background box paints behind the glyphs and grows the bitmap`() {
        val plain = rasterize(
            cue("MMMM", style = CueStyle(fontSizePx = 48f, outlineWidthPx = 0f, shadowOffsetPx = 0f)),
        ).single()
        val boxed = rasterize(
            cue(
                "MMMM",
                style = CueStyle(
                    fontSizePx = 48f,
                    outlineWidthPx = 0f,
                    shadowOffsetPx = 0f,
                    backgroundColor = 0xFFFF0000.toInt(),
                    backgroundPaddingPx = 6f,
                ),
            ),
        ).single()

        assertEquals(
            plain.bitmap.height + 12,
            boxed.bitmap.height,
            "the bitmap must grow by the padding on both sides",
        )
        // The box hangs outside the text box, so the image must anchor higher for the words
        // not to move.
        assertEquals(plain.y - 6, boxed.y, "the padded box must not move the text")

        // The box hugs the glyphs, not the bitmap: an unpositioned cue's bitmap spans the full
        // safe width and the text sits centred inside it, so the probe is the top edge at the
        // horizontal centre, which is padding above the first line: pure box, no glyph.
        val pixels = boxed.bitmap.pixels
        val probe = (boxed.bitmap.width / 2) * 4
        val r = pixels[probe].toInt() and 0xFF
        val g = pixels[probe + 1].toInt() and 0xFF
        val b = pixels[probe + 2].toInt() and 0xFF
        val a = pixels[probe + 3].toInt() and 0xFF
        assertEquals(255, a, "the padded top edge of an opaque box must be opaque")
        assertTrue(r > 200 && g < 50 && b < 50, "the padded top edge must be the box's red, got rgb($r,$g,$b)")

        // Somewhere in the middle the white glyphs must still be white over the red box.
        var sawWhite = false
        for (index in pixels.indices step 4) {
            val rr = pixels[index].toInt() and 0xFF
            val gg = pixels[index + 1].toInt() and 0xFF
            val bb = pixels[index + 2].toInt() and 0xFF
            if (rr > 200 && gg > 200 && bb > 200) { sawWhite = true; break }
        }
        assertTrue(sawWhite, "the text itself must still render in its own colour over the box")
    }

    /** The default style draws no box: nothing outside the glyphs may gain pixels. */
    @Test
    fun `no box by default`() {
        val image = rasterize(
            cue("MMMM", style = CueStyle(fontSizePx = 48f, outlineWidthPx = 0f, shadowOffsetPx = 0f)),
        ).single()
        val pixels = image.bitmap.pixels
        val probe = (image.bitmap.width / 2) * 4
        assertEquals(0, pixels[probe + 3].toInt() and 0xFF, "the top edge of a boxless bitmap stays transparent")
    }

    /**
     * Two TTML paragraphs in one region, drawn with real text (#492): they stack in document order
     * inside the region's padding rather than overlap, sit at its bottom, and the region's
     * background lies under them; a long paragraph breaks its lines at the region's inner width.
     */
    @Test
    fun paragraphsOfARegionStackInsideItWithRealText() {
        val region = io.github.yuroyami.kiteplayer.subtitle.CueRegion(
            "low", left = 0.1f, top = 0.6f, width = 0.8f, height = 0.35f,
            padding = io.github.yuroyami.kiteplayer.subtitle.CueInsets(left = 0.05f, top = 0.05f, right = 0.05f, bottom = 0.05f),
            displayAlign = io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign.After,
            backgroundColor = 0xFF202020.toInt(),
        )
        fun para(text: String, order: Int) = cue(text, layout = CueLayout(alignment = CueAlignment.TopCenter, region = region, regionOrder = order))
        val images = rasterize(para("The second paragraph", 1), para("The first paragraph", 0))
        assertEquals(3, images.size, "the background and two paragraphs")
        val (box, first, second) = images
        assertEquals(listOf(64, 216, 512, 126), listOf(box.x, box.y, box.bitmap.width, box.bitmap.height), "the region's box")
        assertTrue(first.y + first.bitmap.height <= second.y, "the paragraphs overlap: ${first.y}+${first.bitmap.height} > ${second.y}")
        assertEquals(second.y + second.bitmap.height, 216 + 126 - 6, "the block sits on the padded bottom")
        assertTrue(first.x > 64 + 25 && first.x + first.bitmap.width < 64 + 512 - 25, "inside the padding: ${first.x}")
        // A paragraph wider than the region breaks at its inner width, 512 less two pads of 25.6.
        val long = rasterize(para("word ".repeat(40).trim(), 0)).last()
        assertTrue(long.bitmap.width <= 461 + 2 * shadowPad + 1, "broke at ${long.bitmap.width}")
        assertTrue(long.bitmap.height > first.bitmap.height * 2, "into several lines")
    }

    // One cue looks the same on every platform (#1354).

    private val flat = CueStyle(fontSizePx = 40f, outlineWidthPx = 0f, shadowOffsetPx = 0f)

    private fun OverlayImage.alphaAt(x: Int, y: Int) = bitmap.pixels[(y * bitmap.width + x) * 4 + 3].toInt() and 0xFF

    @Test
    fun aStruckLineHasABarThroughIt() {
        fun widest(style: CueStyle): Int {
            val image = rasterize(cue("l l l l", style = style)).single()
            return (0 until image.bitmap.height).maxOf { y -> (0 until image.bitmap.width).count { image.alphaAt(it, y) > 128 } }
        }
        assertTrue(widest(flat.copy(strikeThrough = true)) > 2 * widest(flat))
    }

    @Test
    fun aTranslucentBoxOfTwoLinesHasOneShade() {
        val style = flat.copy(primaryColor = 0, backgroundColor = 0x80000000.toInt(), backgroundPaddingPx = 8f)
        val image = rasterize(cue("one\ntwo", style = style)).single()
        val shades = (0 until image.bitmap.height).map { image.alphaAt(image.bitmap.width / 2, it) }.filter { it > 0 }
        // The first and the last row are the soft edge of the box.
        assertEquals(setOf(0x80), shades.drop(1).dropLast(1).toSet())
    }

    @Test
    fun aLongPlacedLineThatNeverWrapsReachesTheEdgesOfTheOutput() {
        val layout = CueLayout(alignment = CueAlignment.TopCenter, positionX = 0.5f, positionY = 0.5f, wrap = CueWrap.Never)
        val image = rasterize(cue("w".repeat(200), style = flat, layout = layout)).single()
        assertEquals(640, image.bitmap.width)
    }

    @Test
    fun theOutlineOfAPlacedLetterIsNotCut() {
        val layout = CueLayout(alignment = CueAlignment.TopCenter, positionX = 0.5f, positionY = 0.5f)
        for (italic in listOf(false, true)) {
            val style = flat.copy(fontSizePx = 96f, outlineWidthPx = 8f, italic = italic)
            val image = rasterize(cue("W", style = style, layout = layout)).single()
            for (x in listOf(0, image.bitmap.width - 1)) {
                val cut = (0 until image.bitmap.height).count { image.alphaAt(x, it) > 200 }
                assertEquals(0, cut, "solid ink in column $x of ${image.bitmap.width}, italic $italic")
            }
        }
    }

    /** The A of the application's own font is a filled box, which no system font draws (#1382). */
    @Test
    fun anAppFontDrawsACue() {
        val style = CueStyle(fontFamily = "Brand", outlineWidthPx = 0f, shadowOffsetPx = 0f)
        fun share(rasterizer: SubtitleRasterizer): Float {
            val image = rasterizer.rasterize(listOf(cue("AAA", style = style)), 640, 360, 4f).single()
            return solidShare(image.bitmap.pixels, image.bitmap.width)
        }
        val own = DesktopSubtitleRasterizer().apply { useFonts(listOf(boxFont("Brand"))) }
        assertTrue(share(own) > 0.95f, "the box font was not used: ${share(own)}")
        assertTrue(share(DesktopSubtitleRasterizer()) < 0.9f, "a system font drew a box")
    }

    /** AWT looks nowhere else for a letter that a font named by itself lacks. */
    @Test
    fun aLetterTheAppFontLacksComesFromAnother() {
        val own = DesktopSubtitleRasterizer().apply { useFonts(listOf(boxFont("Brand"))) }
        fun ink(text: String): Int {
            val style = CueStyle(fontFamily = "Brand", outlineWidthPx = 0f, shadowOffsetPx = 0f)
            val image = own.rasterize(listOf(cue(text, style = style)), 640, 360, 4f).singleOrNull() ?: return 0
            return image.bitmap.pixels.count { it.toInt() != 0 }
        }
        assertTrue(ink("AHA") > ink("A A"), "the H is not there")
    }
}
