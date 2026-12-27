package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.AssEvent
import io.github.yuroyami.kiteplayer.internal.assScriptOf
import io.github.yuroyami.kiteplayer.internal.isSaidBy
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An ASS event keeps its tags when an app changes its words (#1638). */
class AssEventTest {
    private val italic = CueStyle(italic = true)

    private fun event(text: String) = AssEvent("3,1,Sign,Anna,0,0,0,,$text".encodeToByteArray(), 1_000, 2_000)

    private fun cue(vararg spans: StyledSpan) = SubtitleCue.Text(1_000_000, 3_000_000, spans.toList())

    private fun AssEvent.text() = payload.decodeToString().split(',', limit = 9)[8]

    @Test
    fun theTagsStayAroundTheNewWords() {
        val event = event("{\\pos(100,200)\\t(0,500,\\fs40)}Hello, {\\i1}dear{\\i0} world")
        val cue = cue(StyledSpan("Hello, "), StyledSpan("dear", italic), StyledSpan(" world"))
        assertTrue(cue.isSaidBy(event))
        val changed = event.with(cue.mapText { it.replace("dear", "cruel") }, cue, 0)
        assertEquals("{\\pos(100,200)\\t(0,500,\\fs40)}Hello, {\\i1}cruel{\\i0} world", changed.text())
        assertEquals("48,1,Sign,Anna,0,0,0,", changed.payload.decodeToString().split(',').take(8).joinToString(","))
        assertEquals(1_000L to 2_000L, changed.startMillis to changed.durationMillis)
    }

    @Test
    fun aLineOfOneNewPartKeepsItsPlace() {
        val event = event("{\\an8}One{\\i1}two{\\pos(5,6)}")
        val cue = cue(StyledSpan("One"), StyledSpan("two", italic))
        assertEquals("{\\an8}{\\pos(5,6)}a\\Nb \\{c\\}", event.with(cue.withText("a\nb {c}"), cue, 1).text())
    }

    @Test
    fun aPartOfAnotherStyleGetsTagsAndGivesThemBack() {
        val event = event("Red and blue")
        val cue = cue(StyledSpan("Red and blue"))
        val red = CueStyle(primaryColor = 0xFFFF0000.toInt())
        assertEquals("{\\1c&H0000FF&\\1a&H00&}Red and blue{\\1c&HFFFFFF&\\1a&H00&}", event.with(cue.copy(spans = listOf(StyledSpan("Red and blue", red))), cue, 0).text())
    }

    @Test
    fun aDrawingIsNotText() {
        val event = event("{\\p1}m 0 0 l 10 0{\\p0}word")
        val cue = cue(StyledSpan("word"))
        assertTrue(cue.isSaidBy(event))
        assertEquals("{\\p1}m 0 0 l 10 0{\\p0}other", event.with(cue.withText("other"), cue, 0).text())
    }

    @Test
    fun aScriptIsAHeaderAndItsEvents() {
        val script = assScriptOf(
            "[Script Info]\nPlayResX: 640\n\n[Events]\nFormat: Start, End, Layer, Style, Text\n" +
                "Dialogue: 0:00:01.50,0:00:02.00,2,Sign,Hello, you\nComment: 0:00:01.50,0:00:02.00,2,Sign,no\n",
        )
        assertTrue("PlayResX: 640" in script.header)
        assertTrue("Dialogue" !in script.header)
        val event = script.events.single()
        assertEquals("0,2,Sign,,0,0,0,,Hello, you", event.payload.decodeToString())
        assertEquals(1_500L to 500L, event.startMillis to event.durationMillis)
    }
}
