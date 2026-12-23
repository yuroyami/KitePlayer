package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import kotlin.test.Test
import kotlin.test.assertEquals

/** The system's caption settings, as the override the player draws with (#679). */
class SystemCaptionStyleTest {

    private val yellow = 0xFFFFFF00.toInt()
    private val black = 0xFF000000.toInt()

    @Test
    fun largeYellowOnBlackComesThroughAsItIsSet() {
        val style = systemCaptionOverride(yellow, black, window = 0, CaptionEdge.Unspecified, edgeColor = null, fontFamily = null)
        assertEquals(yellow, style.primaryColor)
        assertEquals(black, style.backgroundColor)
        assertEquals(null, style.outlineColor, "an edge the system leaves unset keeps the author's")
        assertEquals(null, style.shadowColor)
    }

    @Test
    fun anOutlineColoursTheOutlineAndDrawsNoShadow() {
        val style = systemCaptionOverride(null, null, null, CaptionEdge.Outline, edgeColor = 0xFF0000FF.toInt(), fontFamily = null)
        assertEquals(0xFF0000FF.toInt(), style.outlineColor)
        assertEquals(null, style.outlineWidthPx, "the width stays the renderer's")
        assertEquals(0, style.shadowColor)
    }

    @Test
    fun aDropShadowDrawsAShadowAndNoOutline() {
        val style = systemCaptionOverride(null, null, null, CaptionEdge.DropShadow, edgeColor = null, fontFamily = null)
        assertEquals(black, style.shadowColor, "a shadow with no colour of its own is black")
        assertEquals(0f, style.outlineWidthPx)
    }

    @Test
    fun noEdgeDrawsNeither() {
        val style = systemCaptionOverride(null, null, null, CaptionEdge.None, edgeColor = null, fontFamily = null)
        assertEquals(0f, style.outlineWidthPx)
        assertEquals(0, style.shadowColor)
    }

    @Test
    fun theWindowColourStandsInForAMissingLineBackground() {
        val grey = 0x80404040.toInt()
        assertEquals(grey, systemCaptionOverride(null, null, grey, CaptionEdge.Unspecified, null, null).backgroundColor)
        assertEquals(grey, systemCaptionOverride(null, 0, grey, CaptionEdge.Unspecified, null, null).backgroundColor)
        assertEquals(black, systemCaptionOverride(null, black, grey, CaptionEdge.Unspecified, null, null).backgroundColor)
    }

    @Test
    fun nothingSetChangesNothing() {
        assertEquals(SubtitleStyleOverride(), systemCaptionOverride(null, null, null, CaptionEdge.Unspecified, null, null))
    }

    @Test
    fun theTypefaceComesThrough() {
        assertEquals("monospace", systemCaptionOverride(null, null, null, CaptionEdge.Unspecified, null, "monospace").fontFamily)
    }

    /** Apple's four built-in styles, as its framework answered for each of them on macOS 26 (#1216). */
    @Test
    @OptIn(KitePlayerInternalApi::class)
    fun aValueThatGivesWayGoesUnderTheAuthors() {
        val white = 0xFFFFFFFF.toInt()
        val half = 0x80000000.toInt()
        val classic = systemCaptionLook(CaptionValue(white, true), CaptionValue(black, true), CaptionValue(0, true), null, 1f)
        assertEquals(SubtitleStyleOverride(), classic.style)
        assertEquals(SubtitleStyleOverride(primaryColor = white, backgroundColor = black), classic.underAuthor)

        val outline = systemCaptionLook(null, null, null, CaptionValue(CaptionEdge.Outline, true), 1.5f)
        assertEquals(1.5f, outline.scale)
        assertEquals(SubtitleStyleOverride(), outline.style)
        assertEquals(SubtitleStyleOverride(outlineColor = black, shadowColor = 0), outline.underAuthor)

        val transparent = systemCaptionLook(null, CaptionValue(0, false), CaptionValue(half, true), null, 1f)
        assertEquals(SubtitleStyleOverride(), transparent.style, "an unseen line background took the window's place")
        assertEquals(half, transparent.underAuthor?.backgroundColor)

        val own = systemCaptionLook(CaptionValue(yellow, false), null, null, null, 1f)
        assertEquals(yellow, own.style?.primaryColor)
        assertEquals(null, own.underAuthor)
    }
}
