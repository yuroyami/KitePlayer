package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * How an ordered edition's parts are laid out and played (#501): which parts share one reading of
 * a file, which run holds a position, which chapters a viewer is shown, and which stream of a
 * linked file plays for the main file's.
 */
class EditionTimelineTest {

    private fun part(segment: String?, start: Int, end: Int, at: Int, chapter: Int, title: String? = null, hidden: Boolean = false) =
        TimelinePart(title, hidden, segment, start * 1_000_000L, end * 1_000_000L, at * 1_000_000L, chapter)

    @Test
    fun partsThatFollowEachOtherInOneFileShareARun() {
        val timeline = EditionTimeline(
            edition = 0,
            parts = listOf(
                part("op", 1, 4, 0, 0),
                part(null, 0, 3, 3, 1),
                part(null, 3, 5, 6, 2),
                part(null, 7, 9, 8, 3),
                part("ed", 0, 2, 10, 4),
            ),
        )
        assertEquals(
            listOf(Triple("op", 1, 4), Triple(null, 0, 5), Triple(null, 7, 9), Triple("ed", 0, 2)),
            timeline.runs.map { Triple(it.segmentUid, (it.startUs / 1_000_000L).toInt(), (it.endUs / 1_000_000L).toInt()) },
        )
        assertEquals(12_000_000L, timeline.lengthUs)
        // A run's place on the timeline, and the time of its file there.
        assertEquals(listOf(0L, 3_000_000L, 8_000_000L, 10_000_000L), timeline.runs.map { it.atUs })
        assertEquals(7_500_000L, timeline.runs[2].fileUsAt(8_500_000L))
    }

    @Test
    fun partsWithAnotherKeyNeverShareARun() {
        // Two stream runs of one stream (#706): each open counts from zero, so the second starts where the first ends.
        val timeline = EditionTimeline(
            edition = null,
            parts = listOf(
                TimelinePart(null, true, null, 0L, 4_000_000L, 0L, 0, key = "p0"),
                TimelinePart(null, true, null, 4_000_000L, 6_000_000L, 4_000_000L, 1, key = "p4000000"),
            ),
        )
        assertEquals(listOf("p0", "p4000000"), timeline.runs.map { it.key })
        assertFalse(timeline.sameOpen(0, 1))
        assertTrue(timeline.sameOpen(1, 1))
    }

    @Test
    fun aStreamTimelinePlacesEachRunAfterTheOneBefore() {
        val listed = SourceRuns(listOf(SourceRun("p0", Pts(20_000_000L)), SourceRun("p20", Pts(5_000_000L)), SourceRun("p25", Pts(20_000_000L))), 0, Pts(20_000_000L), live = false)
        val item = MediaItem("https://example.com/a.mpd")
        val timeline = streamTimelineOf(item, listed)!!
        assertEquals(listOf(0L, 20_000_000L, 25_000_000L), timeline.runs.map { it.atUs })
        assertEquals(listOf("p0", "p20", "p25"), timeline.runs.map { it.key })
        // Each run is read from zero in its own open.
        assertEquals(listOf(0L, 0L, 0L), timeline.runs.map { it.startUs })
        assertEquals(45_000_000L, timeline.lengthUs)
        assertEquals(2, timeline.runAt(30_000_000L))
        assertEquals(null, timeline.edition)
        assertEquals(emptyList(), timeline.chapters, "the runs are no chapters")
        // A live stream that lists no run after the one it plays, and a run of unknown length before
        // the last make no timeline.
        assertNull(streamTimelineOf(item, listed.copy(live = true, playing = 2, endsAt = null)))
        assertNull(streamTimelineOf(item, listed.copy(runs = listOf(SourceRun("p0", null)) + listed.runs.drop(1))))
        // A last run of unknown length ends where its open ends (#1019).
        val openEnded = streamTimelineOf(item, listed.copy(runs = listed.runs.take(1) + SourceRun("p20", null)))!!
        assertEquals(listOf(0L, 20_000_000L), openEnded.runs.map { it.atUs })
        assertEquals(NO_RUN_END, openEnded.lengthUs)
        assertEquals(1, openEnded.runAt(50_000_000L))
    }

    /** A clip over a stream in runs keeps the part of each run inside it, counted from the clip's start (#1019). */
    @Test
    fun aClipCutsTheStreamTimelineToTheRunsItSpans() {
        val listed = SourceRuns(listOf(SourceRun("p0", Pts(20_000_000L)), SourceRun("p20", Pts(5_000_000L)), SourceRun("p25", Pts(20_000_000L))), 0, Pts(20_000_000L), live = false)
        val item = MediaItem("https://example.com/a.mpd", clip = MediaClip(kotlin.time.Duration.parse("22s"), kotlin.time.Duration.parse("30s")))
        val timeline = streamTimelineOf(item, listed)!!
        assertEquals(listOf("p20", "p25"), timeline.runs.map { it.key })
        assertEquals(listOf(2_000_000L, 0L), timeline.runs.map { it.startUs })
        assertEquals(listOf(5_000_000L, 5_000_000L), timeline.runs.map { it.endUs })
        assertEquals(listOf(0L, 3_000_000L), timeline.runs.map { it.atUs })
        assertEquals(listOf(false, true), timeline.runs.map { it.cut }, "the clip ends inside the last run it reaches")
        assertEquals(8_000_000L, timeline.lengthUs)
        // A clip with no end keeps every run from its start; a clip past every run makes no timeline.
        val open = streamTimelineOf(item.copy(clip = MediaClip(kotlin.time.Duration.parse("10s"))), listed)!!
        assertEquals(listOf(10_000_000L, 0L, 0L), open.runs.map { it.startUs })
        assertEquals(35_000_000L, open.lengthUs)
        assertNull(streamTimelineOf(item.copy(clip = MediaClip(kotlin.time.Duration.parse("50s"))), listed))
        assertNull(streamTimelineOf(item, listed.copy(live = true, playing = 0)), "a live stream with a clip")
    }

    @Test
    fun aLiveStreamTimelineStartsAtThePlayingRunAndGrows() {
        val item = MediaItem("https://example.com/live.mpd")
        // An open that joined the first run 12 s in, with the second run listed and of unknown length.
        val first = SourceRuns(listOf(SourceRun("p0", Pts(20_000_000L)), SourceRun("p20", null)), 0, Pts(8_000_000L), live = true)
        val timeline = streamTimelineOf(item, first)!!
        assertTrue(timeline.growing)
        assertEquals(listOf("p0", "p20"), timeline.runs.map { it.key })
        assertEquals(listOf(0L, 8_000_000L), timeline.runs.map { it.atUs }, "the playing run ends where this open reaches its end")
        assertEquals(NO_RUN_END, timeline.runs[1].endUs)
        assertEquals(NO_RUN_END, timeline.lengthUs, "a growing timeline has no length yet")
        // The open of the second run reports it playing, its end, and a third run.
        val second = SourceRuns(
            listOf(SourceRun("p0", Pts(20_000_000L)), SourceRun("p20", Pts(10_000_000L)), SourceRun("p30", null)),
            1, Pts(10_000_000L), live = true,
        )
        val grown = timeline.withRuns(second)!!
        assertEquals(listOf("p0", "p20", "p30"), grown.runs.map { it.key }, "the indices stay and the new run is added")
        assertEquals(listOf(0L, 8_000_000L, 18_000_000L), grown.runs.map { it.atUs })
        assertEquals(10_000_000L, grown.runs[1].endUs)
        // A run that leaves the window stays on the timeline, and nothing new returns the same timeline.
        val later = second.copy(runs = second.runs.drop(1), playing = 0)
        assertTrue(grown.withRuns(later) === grown)
        // A run that this timeline cannot place drops it.
        assertNull(grown.withRuns(second.copy(runs = listOf(SourceRun("q0", null), SourceRun("q1", null)), playing = 0)))
        // Only a live listing grows a timeline, and a finished one never does.
        assertFalse(streamTimelineOf(item, SourceRuns(first.runs.map { it.copy(duration = Pts(20_000_000L)) }, 0, Pts(20_000_000L), live = false))!!.growing)
    }

    @Test
    fun aKeyedRunOpensTheMainItemWithItsKey() {
        val timeline = EditionTimeline(
            edition = null,
            parts = listOf(
                TimelinePart(null, true, null, 0L, 4_000_000L, 0L, 0, key = "p0"),
                TimelinePart(null, true, null, 0L, 2_000_000L, 4_000_000L, 1, key = "p4000000"),
            ),
        )
        val main = MediaItem("https://example.com/a.mpd")
        assertEquals("p4000000", timeline.itemFor(1, main).demux.streamRun)
        assertEquals("https://example.com/a.mpd", timeline.itemFor(1, main).uri)
        // A run of an ordered edition with no key opens the main item as it is.
        assertEquals(main, EditionTimeline(0, listOf(part(null, 0, 3, 0, 0))).itemFor(0, main))
    }

    @Test
    fun aPositionIsInTheRunThatStartsAtOrBeforeIt() {
        val timeline = EditionTimeline(0, listOf(part(null, 0, 3, 0, 0), part(null, 5, 8, 3, 1)))
        assertEquals(listOf(0, 0, 1, 1, 1), listOf(-1L, 0L, 3_000_000L, 4_999_999L, 6_000_000L).map(timeline::runAt))
    }

    @Test
    fun aViewerIsShownEachChapterOnceAndNoHiddenOne() {
        val timeline = EditionTimeline(
            edition = 0,
            parts = listOf(
                part(null, 0, 2, 0, 0, "Previously"),
                // Two ranges of another file's edition, which one chapter plays whole.
                part("film", 0, 3, 2, 1, "The film"),
                part("film", 5, 8, 5, 1, "The film"),
                part(null, 2, 3, 8, 2, "Credits", hidden = true),
            ),
        )
        assertEquals(
            listOf(Triple("Previously", 0.seconds, 2.seconds), Triple("The film", 2.seconds, 8.seconds)),
            timeline.chapters.map { Triple(it.title, it.start, it.end) },
        )
        assertEquals(listOf(0, 1), timeline.chapters.map { it.index })
    }

    private fun audio(index: Int, language: String?, title: String?) =
        PlayerStreamInfo(index = index, kind = TrackKind.Audio, codec = "aac", language = language, title = title)

    @Test
    fun aLinkedFilePlaysTheStreamThatMatchesByLanguageThenTitleThenPlace() {
        val linked = listOf(
            PlayerStreamInfo(index = 0, kind = TrackKind.Video, codec = "h264"),
            audio(1, "jpn", null),
            audio(2, "eng", "Commentary"),
            audio(3, "eng", "Main"),
        )
        fun match(stream: PlayerStreamInfo, position: Int) = matchingStream(StreamChoice.Like(stream, position), linked)?.index
        assertEquals(3, match(audio(5, "eng", "Main"), 0))
        assertEquals(2, match(audio(5, "eng", "Commentary"), 1))
        // Of the two English ones, the one at the same place among the sounds.
        assertEquals(3, match(audio(5, "eng", null), 2))
        assertEquals(1, match(audio(5, "jpn", "Other"), 2))
        // No language in common: the same place, or else the first.
        assertEquals(2, match(audio(5, "fre", null), 1))
        assertEquals(1, match(audio(5, "fre", null), 7))
        // No sound at all is silence.
        assertEquals(null, matchingStream(StreamChoice.Like(audio(5, "eng", null), 0), linked.take(1)))
    }

    @Test
    fun aLinkedFileTakesTheTrackWithTheSameLanguageAndRole() {
        fun sound(index: Int, language: String, accessibility: Boolean = false, commentary: Boolean = false) =
            PlayerStreamInfo(index, TrackKind.Audio, "aac", language = language, isAccessibility = accessibility, isCommentary = commentary)
        // The roles are listed in another order than in the main file, and no title tells them apart.
        val linked = listOf(sound(0, "eng", commentary = true), sound(1, "fre"), sound(2, "eng", accessibility = true), sound(3, "eng"))
        fun match(stream: PlayerStreamInfo, position: Int) = matchingStream(StreamChoice.Like(stream, position), linked)?.index
        assertEquals(2, match(sound(9, "eng", accessibility = true), 1))
        assertEquals(0, match(sound(9, "eng", commentary = true), 3))
        assertEquals(3, match(sound(9, "eng"), 0))
        // A role the linked file lacks keeps the language.
        assertEquals(1, match(sound(9, "fre", commentary = true), 0))
    }
}
