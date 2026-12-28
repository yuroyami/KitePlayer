package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals

/** The segments of a stream cut a line that runs over their border, and the list of lines has it once (#1585). */
class CutLinesTest {
    private fun line(startMs: Long, endMs: Long, text: String) = SubtitleCue.Text(startMs * 1000, endMs * 1000, listOf(StyledSpan(text)))

    @Test
    fun theTwoPartsOfACutLineAreOneLine() {
        val lines = listOf(line(0, 2000, "a"), line(1000, 2000, "b"), line(2000, 3001, "a"), line(3000, 4000, "a"), line(4500, 5000, "a"))
        assertEquals(listOf(line(0, 4000, "a"), line(1000, 2000, "b"), line(4500, 5000, "a")), joinCutLines(lines))
    }

    @Test
    fun onlyAStreamThatCutsItsLinesHasThemJoined() {
        val book = SubtitleLineBooks.Book()
        book.add(listOf(line(0, 1000, "la"), line(1000, 2000, "la")))
        assertEquals(2, book.snapshot().size)
        assertEquals(1, book.snapshot(cutAtSegments = true).size)
    }
}
