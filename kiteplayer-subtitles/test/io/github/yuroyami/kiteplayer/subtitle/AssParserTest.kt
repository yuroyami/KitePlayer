package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AssParserTest {

    private val header = """
        [Script Info]
        Title: Test
        PlayResX: 1280
        PlayResY: 720

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Open Sans,48,&H00FFFFFF,&H000000FF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,3,1,2,20,20,30,1
        Style: Top,Arial,36,&H0000FFFF,&H000000FF,&H00101010,&H80000000,-1,-1,0,0,100,100,0,0,1,2,0,8,10,10,12,1
    """.trimIndent()

    private fun document(vararg events: String): String =
        header + "\n\n[Events]\n" +
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
            events.joinToString("\n")

    @Test
    fun theYCbCrMatrixHeaderReachesEveryCue() {
        fun matrixOf(line: String?): ScriptColorMatrix? {
            val scriptInfo = if (line == null) header else header.replace("Title: Test", "Title: Test\n$line")
            val text = scriptInfo + "\n\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hi"
            return (AssParser.parse(text).single() as SubtitleCue.Text).layout.scriptColorMatrix
        }
        // No header is an old VSFilter script, which counts as BT.601 at studio range (#499).
        assertEquals(ScriptColorMatrix.Default, matrixOf(null))
        assertEquals(ScriptColorMatrix.Bt601Tv, matrixOf("YCbCr Matrix: TV.601"))
        assertEquals(ScriptColorMatrix.Bt709Pc, matrixOf("YCbCr Matrix: pc.709"))
        assertEquals(ScriptColorMatrix.Smpte240mTv, matrixOf("YCbCr Matrix:  TV.240M "))
        assertEquals(ScriptColorMatrix.FccPc, matrixOf("YCbCr Matrix: PC.FCC"))
        assertEquals(ScriptColorMatrix.None, matrixOf("YCbCr Matrix: None"))
        assertEquals(ScriptColorMatrix.Unknown, matrixOf("YCbCr Matrix: BT.2020"))
        // The embedded form reads the header the container carries.
        val parser = AssParser.trackParser(header.replace("Title: Test", "Title: Test\nYCbCr Matrix: TV.709"))
        val cue = assertNotNull(parser.parseEvent("1,0,Default,,0,0,0,,Hi", 0, 1_000_000))
        assertEquals(ScriptColorMatrix.Bt709Tv, cue.layout.scriptColorMatrix)
    }

    /** A brace that never closes is text, and the words after it stay (#763). */
    @Test
    fun anUnclosedBraceIsShownWithTheTextAfterIt() {
        fun textOf(body: String): String {
            val text = header + "\n\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,$body"
            return (AssParser.parse(text).single() as SubtitleCue.Text).plainText
        }
        assertEquals("He said {smile and left", textOf("He said {smile and left"))
        assertEquals("Bold then {open", textOf("{\\b1}Bold then {open"))
        assertEquals("Hidden note gone", textOf("Hidden {note}note gone"))
    }

    @Test
    fun collisionsReverseReachesTheCue() {
        fun stackingOf(scriptInfo: String): CueStacking {
            val text = scriptInfo + "\n\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hi"
            return (AssParser.parse(text).single() as SubtitleCue.Text).layout.stacking
        }
        // The field is script-wide, so every cue carries the answer.
        assertEquals(CueStacking.FirstAtBottom, stackingOf(header), "no Collisions line means Normal")
        assertEquals(
            CueStacking.LastAtBottom,
            stackingOf(header.replace("Title: Test", "Title: Test\nCollisions: Reverse")),
            "Collisions: Reverse must reach the cue",
        )
        assertEquals(
            CueStacking.FirstAtBottom,
            stackingOf(header.replace("Title: Test", "Title: Test\nCollisions: Normal")),
        )
        assertEquals(
            CueStacking.FirstAtBottom,
            stackingOf(header.replace("Title: Test", "Title: Test\nCollisions: nonsense")),
            "anything that is not Reverse is Normal, a typo included",
        )
    }

    @Test
    fun stylesTimingAndPlainTextComeThroughADocument() {
        val cues = AssParser.parse(
            document("""Dialogue: 0,0:00:01.50,0:00:04.00,Default,,0,0,0,,Hello there"""),
        )
        assertEquals(1, cues.size)
        val cue = cues[0] as SubtitleCue.Text
        assertEquals(1_500_000L, cue.startMicros)
        assertEquals(4_000_000L, cue.endMicros)
        assertEquals("Hello there", cue.plainText)
        val style = cue.spans.single().style
        assertEquals("Open Sans", style.fontFamily)
        assertEquals(48f, style.fontSizePx)
        assertEquals(0xFFFFFFFF.toInt(), style.primaryColor)
        assertEquals(3f, style.outlineWidthPx)
        assertEquals(720, cue.layout.authoredHeight)
        assertEquals(CueAlignment.BottomCenter, cue.layout.alignment)
        // Style margins normalised by PlayRes: 20/1280 horizontally, 30/720 vertically.
        assertEquals(20f / 1280f, cue.layout.marginLeft)
        assertEquals(30f / 720f, cue.layout.marginVertical)
    }

    @Test
    fun aStyledTopLineCarriesItsStyleBoldItalicAndAlignment() {
        val cues = AssParser.parse(
            document("""Dialogue: 0,0:00:00.00,0:00:02.00,Top,,0,0,0,,Sign text"""),
        )
        val cue = cues.single() as SubtitleCue.Text
        val style = cue.spans.single().style
        assertTrue(style.bold, "the Top style declares Bold -1")
        assertTrue(style.italic, "the Top style declares Italic -1")
        assertEquals("Arial", style.fontFamily)
        // &H0000FFFF is blue=00 green=FF red=FF with opaque alpha: yellow in ARGB.
        assertEquals(0xFFFFFF00.toInt(), style.primaryColor)
        assertEquals(CueAlignment.TopCenter, cue.layout.alignment)
    }

    @Test
    fun overrideTagsSplitSpansAndResetRestoresTheBaseStyle() {
        val cues = AssParser.parse(
            document("""Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,plain {\b1\i1}loud{\r} calm"""),
        )
        val cue = cues.single() as SubtitleCue.Text
        assertEquals(listOf("plain ", "loud", " calm"), cue.spans.map { it.text })
        assertTrue(!cue.spans[0].style.bold)
        assertTrue(cue.spans[1].style.bold && cue.spans[1].style.italic)
        assertTrue(!cue.spans[2].style.bold, "\\r must restore the base style")
    }

    @Test
    fun positionAlignmentColourAndFadeOverridesReachTheLayout() {
        val cues = AssParser.parse(
            document(
                """Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,{\an7\pos(640,100)\c&H0000FF&\fad(200,300)}Sign""",
            ),
        )
        val cue = cues.single() as SubtitleCue.Text
        assertEquals(CueAlignment.TopLeft, cue.layout.alignment)
        assertEquals(0.5f, cue.layout.positionX)
        assertEquals(100f / 720f, cue.layout.positionY)
        // &H0000FF& is blue=00 green=00 red=FF: pure red.
        assertEquals(0xFFFF0000.toInt(), cue.spans.single().style.primaryColor)
        assertEquals(200_000L, cue.layout.fadeInMicros)
        assertEquals(300_000L, cue.layout.fadeOutMicros)
    }

    @Test
    fun lineBreaksBreakAndDrawingsAndBlankEventsAreDropped() {
        val cues = AssParser.parse(
            document(
                """Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,line one\Nline two""",
                """Dialogue: 0,0:00:02.00,0:00:04.00,Default,,0,0,0,,{\p1}m 0 0 l 100 0 100 100{\p0}""",
                """Dialogue: 0,0:00:04.00,0:00:06.00,Default,,0,0,0,,""",
            ),
        )
        assertEquals(1, cues.size, "the drawing and the empty event must not become cues")
        assertEquals("line one\nline two", (cues[0] as SubtitleCue.Text).plainText)
    }

    /** `\n` is a soft break, a line only in wrap style 2, and `\h` a space that never wraps, as libass reads them (#629). */
    @Test
    fun aSoftBreakIsASpaceUnlessTheWrapStyleIsTwo() {
        fun cue(text: String, wrapStyleHeader: String? = null): SubtitleCue.Text {
            var script = document("Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,$text")
            if (wrapStyleHeader != null) script = script.replace("PlayResY: 720", "PlayResY: 720\nWrapStyle: $wrapStyleHeader")
            return AssParser.parse(script).single() as SubtitleCue.Text
        }
        val soft = cue("""I told you\nwe would be late""")
        assertEquals("I told you we would be late", soft.plainText)
        assertEquals(CueWrap.Balanced, soft.layout.wrap)

        val byTag = cue("""{\q2}I told you\nwe""")
        assertEquals("I told you\nwe", byTag.plainText, "under \\q2 a soft break is a line")
        assertEquals(CueWrap.Never, byTag.layout.wrap)

        val byHeader = cue("""I told you\nwe""", wrapStyleHeader = "2")
        assertEquals("I told you\nwe", byHeader.plainText, "WrapStyle: 2 in the header makes a soft break a line")
        assertEquals(CueWrap.Never, byHeader.layout.wrap)
        assertEquals("I told you we", cue("""{\q0}I told you\nwe""", wrapStyleHeader = "2").plainText, "\\q changes the header's style")

        assertEquals("\u00A0\u00A0EXIT\u00A0\u00A0", cue("""\h\hEXIT\h\h""").plainText)
    }

    /**
     * The tags inside an animated `\t` describe where the line ends up, so the line shows its start
     * state, and the first alignment and position of a line win, as in libass (#631).
     */
    @Test
    fun anAnimatedTransformShowsItsStartStateAndTheFirstPlacementWins() {
        fun cue(text: String) = AssParser.parse(document("Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,$text")).single() as SubtitleCue.Text
        val plain = cue("Text").spans.single().style
        val animated = cue("""{\t(0,500,\c&H0000FF&\fs50)}Text""").spans.single().style
        assertEquals(plain.primaryColor, animated.primaryColor, "the colour the transform fades to showed at once")
        assertEquals(plain.fontSizePx, animated.fontSizePx)
        val after = cue("""{\t(\fs80\bord0)\b1}Text""").spans.single().style
        assertEquals(plain.fontSizePx, after.fontSizePx)
        assertTrue(after.bold, "a tag after the transform is still read")

        assertEquals(CueAlignment.TopCenter, cue("""{\an8}A{\an2}B""").layout.alignment)
        val placed = cue("""{\pos(100,200)}A{\pos(500,600)}B""").layout
        assertEquals(100f / 1280, placed.positionX)
        assertEquals(200f / 720, placed.positionY)
    }

    @Test
    fun karaokeTagsAreStrippedWithTheirTextKept() {
        val cues = AssParser.parse(
            document("""Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,{\k20}la{\k30}la{\k50}la"""),
        )
        assertEquals("lalala", (cues.single() as SubtitleCue.Text).plainText)
    }

    @Test
    fun eventMarginsBeatStyleMarginsOnlyWhenPositive() {
        val cues = AssParser.parse(
            document("""Dialogue: 0,0:00:00.00,0:00:02.00,Default,,128,0,72,,Margined"""),
        )
        val layout = (cues.single() as SubtitleCue.Text).layout
        assertEquals(0.1f, layout.marginLeft)
        assertEquals(0.1f, layout.marginVertical)
        // MarginR was 0, so the style's 20/1280 stands.
        assertEquals(20f / 1280f, layout.marginRight)
    }

    @Test
    fun theEmbeddedEventFormParsesAgainstTheHeaderStyles() {
        val track = AssParser.trackParser(header)
        val cue = track.parseEvent(
            "1,0,Top,,0,0,0,,{\\b0}embedded",
            startMicros = 7_000_000L,
            endMicros = 9_500_000L,
        )
        assertNotNull(cue)
        assertEquals(7_000_000L, cue.startMicros)
        assertEquals(9_500_000L, cue.endMicros)
        assertEquals("embedded", cue.plainText)
        assertTrue(!cue.spans.single().style.bold, "the \\b0 override must beat the Top style's bold")
        assertTrue(cue.spans.single().style.italic, "untouched style properties must survive")
        assertEquals(CueAlignment.TopCenter, cue.layout.alignment)

        assertNull(track.parseEvent("garbage", 0, 1), "a malformed payload must be dropped, not thrown")
    }

    @Test
    fun aHeaderlessTrackStillYieldsUnstyledCues() {
        val track = AssParser.trackParser("")
        val cue = track.parseEvent("0,0,Missing,,0,0,0,,bare text", 0L, 2_000_000L)
        assertNotNull(cue, "a missing header must degrade to defaults, not to nothing")
        assertEquals("bare text", cue.plainText)
        assertEquals(CueAlignment.BottomCenter, cue.layout.alignment)
    }

    @Test
    fun ssaLegacyStylesAndAlignmentParse() {
        val ssa = """
            [Script Info]
            PlayResX: 640
            PlayResY: 480

            [V4 Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
            Style: Default,Tahoma,24,16777215,255,0,0,0,0,1,1,0,6,10,10,10,0,0

            [Events]
            Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: Marked=0,0:00:01.00,0:00:03.00,Default,,0,0,0,,Old school
        """.trimIndent()
        val cues = AssParser.parse(ssa)
        val cue = cues.single() as SubtitleCue.Text
        assertEquals("Old school", cue.plainText)
        // Legacy alignment 6 is 2+4: top centre.
        assertEquals(CueAlignment.TopCenter, cue.layout.alignment)
        // Decimal 16777215 is white.
        assertEquals(0xFFFFFFFF.toInt(), cue.spans.single().style.primaryColor)
    }

    /** Alpha tags set the alpha alone, and a colour tag keeps the alpha it found (#765). */
    @Test
    fun alphaTagsSetTheAlphaAndColourTagsKeepIt() {
        fun style(text: String) =
            (AssParser.parse(document("Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,$text")).single() as SubtitleCue.Text)
                .spans.single().style
        assertEquals(0x00FFFFFF, style("""{\1a&HFF&}Hidden""").primaryColor, "a hidden fill")
        assertEquals(0xFF000000.toInt(), style("""{\1a&HFF&}Hidden""").outlineColor, "the outline stays")
        val half = style("""{\alpha&H80&}Half""")
        assertEquals(listOf(0x7F, 0x7F, 0x7F), listOf(half.primaryColor, half.outlineColor, half.shadowColor).map { it ushr 24 })
        assertEquals(0x7FFF0000, style("""{\alpha&H80&\c&H0000FF&}Red""").primaryColor, "the colour keeps the alpha")
        assertEquals(0x7FFFFFFF, style("""{\3a&H80&\1a&H80&\3a&H00&}x""").primaryColor)
    }

    // #1637
    @Test
    fun theNameOfAnEventIsItsVoice() {
        val file = document("Dialogue: 0,0:00:00.00,0:00:02.00,Default,Anna,0,0,0,,Hi\nDialogue: 0,0:00:03.00,0:00:04.00,Default,,0,0,0,,Ho")
        assertEquals(listOf("Anna", null), AssParser.parse(file).map { (it as SubtitleCue.Text).voice })
    }
}
