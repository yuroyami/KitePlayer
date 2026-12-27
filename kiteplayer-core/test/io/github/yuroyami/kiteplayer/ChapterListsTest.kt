package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The forms of a chapter list that an app can hand over as text (#1682). */
class ChapterListsTest {

    @Test
    fun aPodcastFileGivesItsChaptersInOrderWithTheirPicturesAndLinks() {
        val text = """{"version":"1.2.0","chapters":[
            {"startTime":168.5,"title":"Second","img":"img/2.jpg","url":"https://example.com/two"},
            {"startTime":0,"endTime":100,"title":"First"},
            {"startTime":200,"title":"Hidden","toc":false},
            {"title":"No time"},
            {"startTime":260,"img":"https://cdn.test/3.jpg"}]}"""
        assertEquals(
            listOf(
                Chapter(0, 0.seconds, 100.seconds, "First"),
                Chapter(1, 168.5.seconds, 260.seconds, "Second", null, "https://example.com/pod/img/2.jpg", "https://example.com/two"),
                Chapter(2, 260.seconds, null, null, null, "https://cdn.test/3.jpg"),
            ),
            Chapters.parse(text, "https://example.com/pod/chapters.json"),
        )
        assertEquals(emptyList(), Chapters.parse("""{"version":"1.2.0","chapters":[]}"""))
        assertNull(Chapters.parse("""{"version":"1.2.0"}"""))
        assertNull(Chapters.parse("""{"chapters": ["""))
    }

    @Test
    fun aWebVttFileGivesItsCuesAsChapters() {
        val text = "\uFEFFWEBVTT\r\n\r\nNOTE a list\r\n\r\n2\r\n00:01:00.500 --> 00:02:00.000 align:start\r\n<v Ann>Rock &amp; roll\r\nlive\r\n\r\n" +
            "00:00.000 --> 00:59.000\r\nIntro\r\n\r\n01:00:00.000 --> 00:00.000\r\nEnd"
        assertEquals(
            listOf(
                Chapter(0, 0.seconds, 59.seconds, "Intro"),
                Chapter(1, 60.5.seconds, 120.seconds, "Rock & roll live"),
                Chapter(2, 60.minutes, null, "End"),
            ),
            Chapters.parse(text),
        )
    }

    @Test
    fun linesThatBeginWithATimeAreChapters() {
        val text = """
            My concert, filmed at 10:30 in the evening.

            02:15 The bridge
            [00:00] Intro
            * 1:02:03 - Credits
            (12:00) Solo: part 1
            90:00.250 ${"\u2013"} Encore
            3:00 - 04:30 Drums
            12:75 is no time
            7:30pm doors open
            https://example.com
        """.trimIndent()
        assertEquals(
            listOf(
                Chapter(0, 0.seconds, 135.seconds, "Intro"),
                Chapter(1, 135.seconds, 180.seconds, "The bridge"),
                Chapter(2, 180.seconds, 270.seconds, "Drums"),
                Chapter(3, 12.minutes, 3723.seconds, "Solo: part 1"),
                Chapter(4, 3723.seconds, 5400_250.milliseconds, "Credits"),
                Chapter(5, 5400_250.milliseconds, null, "Encore"),
            ),
            Chapters.parse(text),
        )
        assertNull(Chapters.parse("Nothing here has a time.\nNot at 10:30 either."))
    }
}
