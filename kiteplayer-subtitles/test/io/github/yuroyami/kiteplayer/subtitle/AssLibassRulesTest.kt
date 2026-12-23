package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

/** The points where the Kotlin ASS reader read a script otherwise than libass does (#1364). */
class AssLibassRulesTest {

    private fun ssa(style: String, text: String = "x") = AssParser.parse(
        """
        [V4 Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
        Style: $style

        [Events]
        Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: Marked=0,0:00:01.00,0:00:03.00,Default,,0,0,0,,$text
        """.trimIndent(),
    ).single() as SubtitleCue.Text

    private val styles = """
        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Open Sans,40,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3,1,2,20,20,30,1
        Style: *Old,Arial,36,&H0000FFFF,&H000000FF,&H00101010,&H80000000,-1,-1,0,0,100,100,0,0,1,2,0,8,10,10,12,1
        Style: Box,Arial,36,&H00FFFFFF,&H000000FF,&H40102030,&H80000000,0,0,0,0,100,100,0,0,3,5,2,2,10,10,12,1
    """.trimIndent()

    private fun cue(text: String, style: String = "Default", header: String = styles) =
        AssParser.trackParser(header).parseEvent("0,0,$style,,0,0,0,,$text", 0L, 1_000_000L)!!

    private fun runs(text: String, style: String = "Default") = cue(text, style).spans.map { it.text to it.style }

    @Test
    fun anSsaFileTakesItsOutlineFromTheBackColour() {
        val style = ssa("Default,Arial,20,65535,65535,65535,-2147483640,-1,0,1,3,0,2,30,30,30,0,0").spans.single().style
        assertEquals(0xFFFFFF00.toInt(), style.primaryColor)
        assertEquals(0x080000, style.outlineColor and 0xFFFFFF)
        assertEquals(style.shadowColor, style.outlineColor)
    }

    @Test
    fun aStarInFrontOfAStyleNameIsNoPartOfIt() {
        for (name in listOf("*Old", "Old", "**Old")) assertEquals("Arial", cue("x", name).spans.single().style.fontFamily, name)
        assertEquals("Arial", runs("""a{\r*Old}b""")[1].second.fontFamily)
    }

    @Test
    fun anUnknownStyleIsTheScriptsDefault() {
        val cue = cue("x", "Missing")
        assertEquals("Open Sans", cue.spans.single().style.fontFamily)
        assertEquals(20f / 384f, cue.layout.marginLeft)
        // A reset to a name nobody knows goes back to the line's own style.
        assertEquals("Arial", runs("""{\b0}a{\rMissing}b""", "Old")[1].second.fontFamily)
        assertEquals(true, runs("""{\b0}a{\rMissing}b""", "Old")[1].second.bold)
    }

    @Test
    fun aTagWithNoValueGoesBackToTheStyleOfTheLine() {
        val own = cue("x").spans.single().style
        val set = """{\c&H0000FF&\3c&H0000FF&\4c&H0000FF&\1a&H80&\b1\i1\u1\s1\bord9\shad9\fs90\fnArial}a"""
        val bare = """{\c\3c\4c\1a\b\i\u\s\bord\shad\fs\fn}b"""
        assertEquals(own, runs(set + bare)[1].second)
        assertEquals(own.primaryColor, runs("""{\1c&H0000FF&}a{\1c}b""")[1].second.primaryColor)
        // The style of the line, and not the plain one.
        assertEquals(true, runs("""{\b0}a{\b}b""", "Old")[1].second.bold)
        assertEquals("Arial", runs("""{\fnTahoma}a{\fn}b""", "Old")[1].second.fontFamily)
    }

    @Test
    fun weightsAndRelativeSizesAreRead() {
        assertEquals(true, runs("""{\b700}a""")[0].second.bold)
        assertEquals(false, runs("""{\b1}a{\b400}b""")[1].second.bold)
        assertEquals(48f, runs("""{\fs+2}a""")[0].second.fontSizePx)
        assertEquals(32f, runs("""{\fs-2}a""")[0].second.fontSizePx)
        assertEquals(40f, runs("""{\fs-20}a""")[0].second.fontSizePx, "a size of nothing is the style's own")
        assertEquals(40f, runs("""{\fscx200\fsp5}a""")[0].second.fontSizePx, "scales are not sizes")
    }

    @Test
    fun anEscapedBraceIsABrace() {
        assertEquals("a {b} c", cue("""a \{{}b} c""").plainText, "as FFmpeg writes a brace")
        assertEquals("a {b} c", cue("""a \{b\} c""").plainText)
        assertEquals("a {b} c", cue("""{\i1}a \{b\} c""").plainText)
    }

    @Test
    fun anOpaqueBoxStandsBehindTheText() {
        val box = cue("x", "Box").spans.single().style
        // The box takes the outline's colour, and its padding is the outline's width.
        assertEquals(0xBF302010.toInt(), box.backgroundColor)
        assertEquals(5f, box.backgroundPaddingPx)
        assertEquals(0f, box.outlineWidthPx)
        assertEquals(0xFF0000FF.toInt(), cue("""{\3a&H00&\3c&HFF0000&}x""", "Box").spans.single().style.backgroundColor)
        assertEquals(0, cue("x").spans.single().style.backgroundColor, "an outline is no box")
        val reset = runs("""a{\rBox}b{\r}c""")
        assertEquals(listOf(0, 0xBF302010.toInt(), 0), reset.map { it.second.backgroundColor })
    }
}
