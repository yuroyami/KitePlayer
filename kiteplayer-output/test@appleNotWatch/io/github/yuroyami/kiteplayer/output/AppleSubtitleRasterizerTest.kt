package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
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
 * The CoreText rasterizer proved with real text: a cue
 * becomes pixels, lands where the Android arithmetic would put it, and the outline colour is
 * present beside the fill. Placement comes from `cueOrigin`, which the desktop and Android
 * rasterizers use as well; these arms hold the Apple half to it.
 */
class AppleSubtitleRasterizerTest {

    /**
     * The default [CueStyle] draws a one pixel drop shadow, so every default-styled bitmap is one
     * pixel wider and taller than the text inside it. Placement still measures the TEXT box, which
     * is why the numbers below subtract this rather than shifting.
     */
    private val shadowPad = 1

    private fun cue(
        text: String,
        alignment: CueAlignment = CueAlignment.BottomCenter,
        style: CueStyle = CueStyle(),
    ) = SubtitleCue.Text(
        startMicros = 0,
        endMicros = 1_000_000,
        spans = listOf(StyledSpan(text, style)),
        layout = CueLayout(alignment = alignment),
    )

    @Test
    fun aCueBecomesPixelsAtTheBottomCentre() {
        val images = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("Hello from KitePlayer")),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        )
        assertEquals(1, images.size)
        val image = images.single()
        assertTrue(image.bitmap.width > 0 && image.bitmap.height > 0, "the cue rasterised to nothing")

        var drawn = 0
        val pixels = image.bitmap.pixels
        for (index in 3 until pixels.size step 4) {
            if ((pixels[index].toInt() and 0xFF) > 0) drawn++
        }
        assertTrue(drawn > 50, "the bitmap has $drawn non-transparent pixels; text did not draw")

        // Bottom centre, the Android arithmetic verbatim: y = height - margin - textHeight.
        val expectedY = 360 - (360 * 0.05f).toInt() - (image.bitmap.height - shadowPad)
        assertEquals(expectedY, image.y, "the cue is not at the bottom margin")
        assertTrue(
            image.x in 0..(640 - image.bitmap.width),
            "the cue is horizontally outside the viewport at x=${image.x}",
        )
    }

    /**
     * Two TTML paragraphs in one region, drawn by CoreText (#492): they stack in document order
     * inside the region's padding, sit at its bottom, and the region's background lies under them.
     * A long paragraph breaks its lines at the region's inner width.
     */
    @Test
    fun paragraphsOfARegionStackInsideItWithRealText() {
        val region = io.github.yuroyami.kiteplayer.subtitle.CueRegion(
            "low", left = 0.1f, top = 0.6f, width = 0.8f, height = 0.35f,
            padding = io.github.yuroyami.kiteplayer.subtitle.CueInsets(left = 0.05f, top = 0.05f, right = 0.05f, bottom = 0.05f),
            displayAlign = io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign.After,
            backgroundColor = 0xFF202020.toInt(),
        )
        fun para(text: String, order: Int) = SubtitleCue.Text(
            startMicros = 0,
            endMicros = 1_000_000,
            spans = listOf(StyledSpan(text, CueStyle())),
            layout = CueLayout(alignment = CueAlignment.TopCenter, region = region, regionOrder = order),
        )
        fun draw(vararg cues: SubtitleCue) = AppleSubtitleRasterizer().rasterize(cues.toList(), 640, 360, 1f)
        val images = draw(para("The second paragraph", 1), para("The first paragraph", 0))
        assertEquals(3, images.size, "the background and two paragraphs")
        val (box, first, second) = images
        assertEquals(listOf(64, 216, 512, 126), listOf(box.x, box.y, box.bitmap.width, box.bitmap.height), "the region's box")
        assertTrue(first.y + first.bitmap.height <= second.y, "the paragraphs overlap: ${first.y}+${first.bitmap.height} > ${second.y}")
        assertEquals(second.y + second.bitmap.height, 216 + 126 - 6, "the block sits on the padded bottom")
        assertTrue(first.x > 64 + 25 && first.x + first.bitmap.width < 64 + 512 - 25, "inside the padding: ${first.x}")
        // A paragraph wider than the region breaks at its inner width, 512 less two pads of 25.6.
        val long = draw(para("word ".repeat(40).trim(), 0)).last()
        assertTrue(long.bitmap.width <= 461 + 2 * shadowPad + 1, "broke at ${long.bitmap.width}")
        assertTrue(long.bitmap.height > first.bitmap.height * 2, "into several lines")
    }

    // An authored position is the anchor the alignment names, as on the desktop and Android.
    @Test
    fun aPositionedCueIsAnchoredOnTheAuthoredPoint() {
        fun placed(alignment: CueAlignment, x: Float, y: Float) = AppleSubtitleRasterizer().rasterize(
            cues = listOf(
                SubtitleCue.Text(
                    startMicros = 0,
                    endMicros = 1_000_000,
                    spans = listOf(StyledSpan("pos", CueStyle())),
                    layout = CueLayout(alignment = alignment, positionX = x, positionY = y),
                ),
            ),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()
        val bottom = placed(CueAlignment.BottomCenter, 0.5f, 0.5f)
        assertEquals(320 - (bottom.bitmap.width - shadowPad) / 2, bottom.x, "an \\an2 anchor centres the text on the point")
        assertEquals(180 - (bottom.bitmap.height - shadowPad), bottom.y, "an \\an2 anchor puts the bottom of the text on the point")
        val top = placed(CueAlignment.TopLeft, 0.25f, 0.25f)
        // One column on each side is room for the outline (#1354).
        assertEquals(160 - 1, top.x, "an \\an7 anchor puts the left edge on the point")
        assertEquals(90, top.y, "an \\an7 anchor puts the top edge on the point")
    }

    // A pre-rendered region scales its extent with its origin, as on the desktop and Android.
    @Test
    fun aBitmapRegionScalesItsExtentWithItsOrigin() {
        val region = BitmapRegion(
            x = 100, y = 50, width = 4, height = 4,
            canvasWidth = 320, canvasHeight = 180,
            bitmap = RgbaBitmap(4, 4, ByteArray(4 * 4 * 4) { 0x7F }),
        )
        val image = AppleSubtitleRasterizer().rasterize(
            cues = listOf(SubtitleCue.Bitmap(0, 1_000_000, listOf(region))),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()
        assertEquals(listOf(200, 100, 8, 8), listOf(image.x, image.y, image.bitmap.width, image.bitmap.height))
    }

    @Test
    fun theOutlineColourAppearsBesideTheFill() {
        val images = AppleSubtitleRasterizer().rasterize(
            cues = listOf(
                cue(
                    "O",
                    style = CueStyle(
                        // Big on purpose: at subtitle sizes a 3 px stroke swallows a thin glyph
                        // stem whole, and this arm needs surviving fill INTERIOR to count.
                        fontSizePx = 96f,
                        primaryColor = 0xFFFF0000.toInt(),
                        outlineColor = 0xFF00FF00.toInt(),
                        outlineWidthPx = 3f,
                    ),
                ),
            ),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        )
        val pixels = images.single().bitmap.pixels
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

    @Test
    fun twoBottomCuesStackUpward() {
        val images = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("first"), cue("second")),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        )
        assertEquals(2, images.size)
        assertTrue(
            images[1].y + images[1].bitmap.height <= images[0].y,
            "the second cue (y=${images[1].y}) does not stack above the first (y=${images[0].y})",
        )
    }

    @Test
    fun theSubPositionLiftsTheImplicitStackByTheViewportFraction() {
        val bottom = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("line")),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()
        val lifted = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("line")),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
            position = 0.5f,
        ).single()
        // Anchoring at half the height moves the cue up by exactly half the viewport.
        assertEquals(bottom.y - 180, lifted.y, "sub-pos 0.5 must lift the stack by half the height")
        assertEquals(bottom.x, lifted.x, "and never touch the horizontal")
    }

    /**
     * ASS `Collisions: Reverse`: the LAST cue takes the bottom and the earlier ones move up, so
     * a block of overlapping cues reads top down.
     */
    @Test
    fun reverseStackingPutsTheLastCueAtTheBottom() {
        fun stacked(mode: CueStacking) = AppleSubtitleRasterizer().rasterize(
            cues = listOf("first", "second").map { text ->
                SubtitleCue.Text(
                    startMicros = 0,
                    endMicros = 1_000_000,
                    spans = listOf(StyledSpan(text, CueStyle())),
                    layout = CueLayout(alignment = CueAlignment.BottomCenter, stacking = mode),
                )
            },
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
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
        assertEquals(normal[0].y, reverse[1].y, "the bottom slot must be the same slot")
        assertEquals(normal[1].y, reverse[0].y, "and so must the one above it")
    }

    // ── per-span size and outline, flattened to the first span until 2026-08-30 ─────────────

    private fun spans(vararg parts: Pair<String, CueStyle>) = AppleSubtitleRasterizer().rasterize(
        cues = listOf(
            SubtitleCue.Text(
                startMicros = 0,
                endMicros = 1_000_000,
                spans = parts.map { (text, style) -> StyledSpan(text, style) },
                layout = CueLayout(alignment = CueAlignment.BottomCenter),
            ),
        ),
        viewportWidth = 640,
        viewportHeight = 360,
        fontScale = 1f,
    ).single()

    @Test
    fun eachSpanKeepsItsOwnSize() {
        val mixed = spans("aa" to CueStyle(fontSizePx = 12f), "bb" to CueStyle(fontSizePx = 48f))
        val bothSmall = spans("aa" to CueStyle(fontSizePx = 12f), "bb" to CueStyle(fontSizePx = 12f))
        val bothBig = spans("aa" to CueStyle(fontSizePx = 48f), "bb" to CueStyle(fontSizePx = 48f))
        assertEquals(bothBig.bitmap.height, mixed.bitmap.height, "the tallest span must set the line height")
        assertTrue(
            bothSmall.bitmap.height < mixed.bitmap.height,
            "12px alone must be shorter (${bothSmall.bitmap.height} vs ${mixed.bitmap.height})",
        )
    }

    @Test
    fun twoSpansDrawTheirTwoOutlineColours() {
        val image = spans(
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
        )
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

    @Test
    fun aNamedFontFamilyIsUsedAndAnUnknownOneFallsBack() {
        val system = spans("Handgloves" to CueStyle(fontSizePx = 64f))
        // Helvetica ships on every Apple system and is not the UI face, so asking for it has to
        // change the pixels.
        val named = spans("Handgloves" to CueStyle(fontSizePx = 64f, fontFamily = "Helvetica"))
        assertFalse(
            system.bitmap.pixels.contentEquals(named.bitmap.pixels),
            "a named family must actually be used",
        )
        val missing = spans(
            "Handgloves" to CueStyle(fontSizePx = 64f, fontFamily = "NoSuchFamilyOnThisSystem"),
        )
        assertTrue(
            system.bitmap.pixels.contentEquals(missing.bitmap.pixels),
            "a family this system does not have must fall back to the system face, not to a lookalike",
        )
    }

    // ── the shadow pass, which this rasterizer ignored until 2026-08-30 ─────────────────────

    private fun shadowed(style: CueStyle) = AppleSubtitleRasterizer().rasterize(
        cues = listOf(cue("shadowed", style = style)),
        viewportWidth = 640,
        viewportHeight = 360,
        fontScale = 1f,
    ).single()

    @Test
    fun theShadowIsDrawnInItsOwnColour() {
        val image = shadowed(
            CueStyle(
                fontSizePx = 96f,
                primaryColor = 0xFFFFFFFF.toInt(),
                outlineColor = 0xFF000000.toInt(),
                shadowColor = 0xFFFF0000.toInt(),
                shadowOffsetPx = 8f,
            ),
        )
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
    fun aShadowGrowsTheBitmapAndLeavesTheTextWhereItWas() {
        val none = shadowed(CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))
        val withShadow = shadowed(CueStyle(fontSizePx = 20f, shadowOffsetPx = 8f))
        assertEquals(none.bitmap.width + 8, withShadow.bitmap.width, "the bitmap must grow by the offset")
        assertEquals(none.bitmap.height + 8, withShadow.bitmap.height, "on both axes")
        // The shadow falls down and right, so the text box does not move: the extra pixels hang
        // off the bottom-right corner.
        assertEquals(none.x, withShadow.x, "a shadow must not move the text sideways")
        assertEquals(none.y, withShadow.y, "a shadow must not move the text up or down")
    }

    @Test
    fun aShadowThatReachesUpAndLeftMovesTheBitmapInsteadOfTheText() {
        val none = shadowed(CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))
        val behind = shadowed(CueStyle(fontSizePx = 20f, shadowOffsetPx = -8f))
        assertEquals(none.bitmap.width + 8, behind.bitmap.width)
        assertEquals(none.x - 8, behind.x, "the bitmap must start where the shadow does")
        assertEquals(none.y - 8, behind.y)
    }

    @Test
    fun aTransparentShadowCostsNothing() {
        val off = shadowed(CueStyle(fontSizePx = 20f, shadowOffsetPx = 0f))
        val invisible = shadowed(CueStyle(fontSizePx = 20f, shadowColor = 0x00FF0000, shadowOffsetPx = 8f))
        assertEquals(off.bitmap.width, invisible.bitmap.width, "a shadow nobody can see must not grow the bitmap")
        assertTrue(off.bitmap.pixels.contentEquals(invisible.bitmap.pixels), "and must not change a pixel")
    }

    // ── CueWrap, which this rasterizer ignored until 2026-08-30 ─────────────────────────────

    /** A cue that greedy-wraps onto two very uneven lines, which is what balancing is for. */
    private val lopsided = "a subtitle long enough that the safe width forces it onto more than one line"

    private fun withWrap(mode: CueWrap, text: String = lopsided) =
        AppleSubtitleRasterizer().rasterize(
            cues = listOf(
                SubtitleCue.Text(
                    startMicros = 0,
                    endMicros = 1_000_000,
                    spans = listOf(StyledSpan(text, CueStyle())),
                    layout = CueLayout(alignment = CueAlignment.BottomCenter, wrap = mode),
                ),
            ),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()

    @Test
    fun neverKeepsALongCueOnOneLine() {
        val never = withWrap(CueWrap.Never)
        val greedy = withWrap(CueWrap.None)
        assertTrue(
            never.bitmap.height < greedy.bitmap.height,
            "Never must not break, so it must be shorter than the wrapped cue: " +
                "${never.bitmap.height} vs ${greedy.bitmap.height}",
        )
        assertTrue(
            never.bitmap.width > (640 * 0.9).toInt(),
            "the one long line is wider than the safe area, so the bitmap must grow past it, " +
                "was ${never.bitmap.width}",
        )
        assertTrue(never.bitmap.width <= 640, "and must stop at the viewport, was ${never.bitmap.width}")
    }

    @Test
    fun balancedKeepsTheLineCountAndEvensTheLinesOut() {
        val greedy = withWrap(CueWrap.None)
        val balanced = withWrap(CueWrap.Balanced)
        assertEquals(
            greedy.bitmap.height,
            balanced.bitmap.height,
            "balancing must not add or remove a line, only move the break",
        )
        assertTrue(
            balanced.bitmap.width < greedy.bitmap.width,
            "and it must actually move it: a balanced two-liner is narrower than a greedy one " +
                "(${balanced.bitmap.width} vs ${greedy.bitmap.width})",
        )
    }

    @Test
    fun aCueThatFitsOnOneLineRendersTheSameWhateverTheWrapModeSays() {
        val balanced = withWrap(CueWrap.Balanced, "short")
        for (mode in listOf(CueWrap.None, CueWrap.Never)) {
            val other = withWrap(mode, "short")
            assertTrue(
                balanced.bitmap.pixels.contentEquals(other.bitmap.pixels),
                "nothing to break, so $mode must render like Balanced",
            )
            assertEquals(balanced.x, other.x, "and must land in the same place")
        }
    }

    // The background box, the same pixel arms as the desktop test.

    @Test
    fun aBackgroundBoxPaintsBehindTheGlyphsAndGrowsTheBitmap() {
        fun raster(style: CueStyle) = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("MMMM", style = style)),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()
        val plain = raster(CueStyle(fontSizePx = 48f, outlineWidthPx = 0f, shadowOffsetPx = 0f))
        val boxed = raster(
            CueStyle(
                fontSizePx = 48f, outlineWidthPx = 0f, shadowOffsetPx = 0f,
                backgroundColor = 0xFFFF0000.toInt(), backgroundPaddingPx = 6f,
            ),
        )
        assertEquals(plain.bitmap.height + 12, boxed.bitmap.height, "the bitmap must grow by the padding")
        assertEquals(plain.y - 6, boxed.y, "the padded box must not move the text")

        // Scanning row-major from the top, the first SOLID pixel must be the box, never a glyph:
        // that is what "under the text, padded past it" means in pixels, without assuming where
        // CoreText's first line sits or where the glyph gaps fall. The solidity floor skips the
        // box edge's own antialiasing.
        val firstSolid = firstSolidPixel(boxed.bitmap.pixels)
        assertTrue(firstSolid >= 0, "nothing solid painted at all")
        val r = boxed.bitmap.pixels[firstSolid].toInt() and 0xFF
        val g = boxed.bitmap.pixels[firstSolid + 1].toInt() and 0xFF
        val b = boxed.bitmap.pixels[firstSolid + 2].toInt() and 0xFF
        assertTrue(r > 150 && r > 2 * g && r > 2 * b, "the first solid paint must be the box's red, got rgb($r,$g,$b)")

        var sawWhite = false
        val boxedPixels = boxed.bitmap.pixels
        for (index in boxedPixels.indices step 4) {
            val rr = boxedPixels[index].toInt() and 0xFF
            val gg = boxedPixels[index + 1].toInt() and 0xFF
            val bb = boxedPixels[index + 2].toInt() and 0xFF
            if (rr > 200 && gg > 200 && bb > 200) { sawWhite = true; break }
        }
        assertTrue(sawWhite, "the text itself must still render in its own colour over the box")
    }

    /** The first pixel, row-major, whose alpha clears the antialiasing floor; -1 when none does. */
    private fun firstSolidPixel(pixels: ByteArray): Int {
        for (at in pixels.indices step 4) {
            if ((pixels[at + 3].toInt() and 0xFF) > 127) return at
        }
        return -1
    }

    @Test
    fun noBoxByDefault() {
        val image = AppleSubtitleRasterizer().rasterize(
            cues = listOf(cue("MMMM", style = CueStyle(fontSizePx = 48f, outlineWidthPx = 0f, shadowOffsetPx = 0f))),
            viewportWidth = 640,
            viewportHeight = 360,
            fontScale = 1f,
        ).single()
        // Without a box, nothing anywhere may be red-dominant: white glyphs and their grey
        // antialiasing are all the bitmap holds. This is the assertion that goes red when a
        // default-transparent box ever starts painting.
        val pixels = image.bitmap.pixels
        for (at in pixels.indices step 4) {
            val r = pixels[at].toInt() and 0xFF
            val g = pixels[at + 1].toInt() and 0xFF
            val b = pixels[at + 2].toInt() and 0xFF
            assertTrue(
                !(r > 150 && r > 2 * g && r > 2 * b),
                "a boxless bitmap painted something red-dominant at byte $at: rgb($r,$g,$b)",
            )
        }
    }

    private fun draw(text: String, style: CueStyle, height: Int = 360, layout: CueLayout = CueLayout()): OverlayImage =
        AppleSubtitleRasterizer().rasterize(
            listOf(SubtitleCue.Text(0, 1_000_000, listOf(StyledSpan(text, style)), layout)), height * 16 / 9, height, 1f,
        ).single()

    private fun OverlayImage.alphaAt(x: Int, y: Int) = bitmap.pixels[(y * bitmap.width + x) * 4 + 3].toInt() and 0xFF

    /** The outline is drawn under the text, so all of the white stays at every size (#1352). */
    @Test
    fun theOutlineLeavesTheWhiteOfTheText() {
        fun whiteInk(image: OverlayImage) = (1 until image.bitmap.pixels.size step 4).sumOf { image.bitmap.pixels[it].toInt() and 0xFF }
        for (height in listOf(360, 720, 1080)) {
            val bare = whiteInk(draw("Hello", CueStyle(outlineWidthPx = 0f, shadowOffsetPx = 0f), height))
            val outlined = whiteInk(draw("Hello", CueStyle(shadowOffsetPx = 0f), height))
            assertTrue(outlined > bare * 9 / 10, "at $height lines ${outlined * 100 / bare}% of the white is left")
        }
    }

    /** Each line follows the side of the cue, not the natural side of its script (#1353). */
    @Test
    fun theLinesOfACueAreAlignedToItsSide() {
        fun columns(alignment: CueAlignment): Pair<IntRange, IntRange> {
            val style = CueStyle(outlineWidthPx = 0f, shadowOffsetPx = 0f)
            val image = draw("I have been waiting for you here\nYes", style, 1080, CueLayout(alignment = alignment))
            fun ink(rows: IntRange): IntRange {
                val drawn = (0 until image.bitmap.width).filter { x -> rows.any { image.alphaAt(x, it) > 0 } }
                return drawn.first()..drawn.last()
            }
            val half = image.bitmap.height / 2
            return ink(0 until half) to ink(half until image.bitmap.height)
        }
        val (long, short) = columns(CueAlignment.BottomCenter)
        assertTrue(kotlin.math.abs((long.first + long.last) - (short.first + short.last)) <= 8, "centres of $long and $short")
        val (longRight, shortRight) = columns(CueAlignment.BottomRight)
        assertTrue(kotlin.math.abs(longRight.last - shortRight.last) <= 4, "right ends of $longRight and $shortRight")
    }

    // One cue looks the same on every platform (#1354).

    private val flat = CueStyle(fontSizePx = 40f, outlineWidthPx = 0f, shadowOffsetPx = 0f)

    @Test
    fun aStruckLineHasABarThroughIt() {
        fun widest(style: CueStyle): Int {
            val image = draw("l l l l", style)
            return (0 until image.bitmap.height).maxOf { y -> (0 until image.bitmap.width).count { image.alphaAt(it, y) > 128 } }
        }
        assertTrue(widest(flat.copy(strikeThrough = true)) > 2 * widest(flat))
    }

    @Test
    fun aTranslucentBoxOfTwoLinesHasOneShade() {
        val style = flat.copy(primaryColor = 0, backgroundColor = 0x80000000.toInt(), backgroundPaddingPx = 8f)
        val image = draw("one\none", style)
        val shades = (0 until image.bitmap.height).map { image.alphaAt(image.bitmap.width / 2, it) }.filter { it > 100 }.toSet()
        assertTrue(shades.all { it in 126..130 }, "$shades")
    }

    @Test
    fun aLongPlacedLineThatNeverWrapsReachesTheEdgesOfTheOutput() {
        val layout = CueLayout(alignment = CueAlignment.TopCenter, positionX = 0.5f, positionY = 0.5f, wrap = CueWrap.Never)
        assertEquals(640, draw("w".repeat(200), flat, layout = layout).bitmap.width)
    }

    @Test
    fun theOutlineOfAPlacedLetterIsNotCut() {
        val layout = CueLayout(alignment = CueAlignment.TopCenter, positionX = 0.5f, positionY = 0.5f)
        val image = draw("W", flat.copy(fontSizePx = 96f, outlineWidthPx = 8f), layout = layout)
        for (x in listOf(0, image.bitmap.width - 1)) {
            assertEquals(0, (0 until image.bitmap.height).count { image.alphaAt(x, it) > 200 }, "solid ink in column $x")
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
        val own = AppleSubtitleRasterizer().apply { useFonts(listOf(boxFont("Brand"))) }
        assertTrue(share(own) > 0.95f, "the box font was not used: ${share(own)}")
        assertTrue(share(AppleSubtitleRasterizer()) < 0.9f, "a system font drew a box")
    }
}
