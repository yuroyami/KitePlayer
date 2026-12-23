package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.HearingImpairedNotes
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals

/** Notes that cover two lines, times that are no names, and the speaker mark of a broadcast (#1379). */
class HearingImpairedShapesTest {

    private fun shown(vararg spans: StyledSpan, mode: HearingImpairedNotes = HearingImpairedNotes.Hide): List<String> =
        hideHearingImpairedNotes(listOf(SubtitleCue.Text(0, 1_000_000, spans.toList())), mode)
            .map { cue -> (cue as SubtitleCue.Text).spans.joinToString("") { it.text } }

    private fun shown(text: String, mode: HearingImpairedNotes = HearingImpairedNotes.Hide) = shown(StyledSpan(text), mode = mode)

    @Test
    fun aSoundDescriptionOverTwoLinesGoes() {
        assertEquals(emptyList(), shown("[indistinct chatter\nover the radio]"))
        assertEquals(listOf("Come in."), shown("[knocking on\nthe door] Come in."))
        assertEquals(listOf("Come in."), shown("Come in.\n[knocking on\nthe door]"))
        assertEquals(emptyList(), shown("（ドアを\n叩く音）"))
        assertEquals(emptyList(), shown("(knocking on\nthe door)"))
        assertEquals(listOf("He (the one\nwe saw) left."), shown("He (the one\nwe saw) left."), "a parenthesis inside a line stays")
        assertEquals(listOf("He\nleft."), shown("He (the one\nwe saw)\nleft.", HearingImpairedNotes.HideStrict))
    }

    @Test
    fun aNoteOverTwoLinesAndTwoStylesGoes() {
        val italic = CueStyle(italic = true)
        assertEquals(listOf("Come in."), shown(StyledSpan("[knocking", italic), StyledSpan(" on\nthe"), StyledSpan(" door] Come in.", italic)))
    }

    @Test
    fun aTimeInCapitalsKeepsItsHour() {
        assertEquals(listOf("IT'S 7:30 IN NEW YORK"), shown("IT'S 7:30 IN NEW YORK"))
        assertEquals(listOf("WE LEAVE AT 10:15"), shown("WE LEAVE AT 10:15"))
        assertEquals(listOf("Hello"), shown("MAN:\nHello"), "a name alone on its line")
    }

    @Test
    fun aBroadcastSpeakerMarkerDoesNotKeepTheName() {
        assertEquals(listOf(">> GOOD EVENING."), shown(">> REPORTER: GOOD EVENING."))
        assertEquals(listOf(">>> GOOD EVENING."), shown(">>> REPORTER: GOOD EVENING."))
        assertEquals(listOf(">>GOOD EVENING."), shown(">>REPORTER: GOOD EVENING."))
        assertEquals(emptyList(), shown(">> [LAUGHTER]"))
    }
}
