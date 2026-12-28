package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.LiveWindow
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PauseReason
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.ViewerSeeking
import io.github.yuroyami.kiteplayer.ViewerRules
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The snapshot to session mapping, which is the half that has no platform in it.
 *
 * Next and previous are the interesting ones: they have to answer for the order the listener is
 * hearing, so a shuffled queue asks the play order and not the list order.
 */
class MediaSessionStateTest {

    private fun snapshot(
        status: PlaybackStatus = PlaybackStatus.Paused,
        queueSize: Int = 0,
        queueIndex: Int = -1,
        queueOrder: List<Int> = emptyList(),
        loop: LoopMode = LoopMode.Off,
        metadata: Map<String, String> = emptyMap(),
        media: MediaItem = MediaItem(uri = "/films/holiday.mkv"),
        chapters: List<Chapter> = emptyList(),
    ) = PlayerSnapshot(
        chapters = chapters,
        status = status,
        media = media,
        duration = 60.seconds,
        seekable = true,
        metadata = metadata,
        loop = loop,
        queue = List(queueSize) { MediaItem(uri = "/films/$it.mkv") },
        queueIndex = queueIndex,
        queueOrder = queueOrder,
    )

    /** The session has the list the player shows, the app's own included, and is told of each crossing (#1682). */
    @Test
    fun theSessionFollowsTheChapters() {
        val list = listOf(Chapter(0, 5.seconds, 20.seconds, "one"), Chapter(1, 20.seconds, null, "two"))
        val at = { seconds: Int -> snapshot(PlaybackStatus.Playing, chapters = list).toMediaSessionState(Progress(position = seconds.seconds)) }
        assertEquals(list, at(0).metadata().chapters)
        assertEquals(listOf(null, "one", "two"), listOf(0, 5, 20).map { at(it).chapter?.title })
        assertTrue(at(20).needsPush(at(19), 1.seconds), "a crossing is news")
        assertFalse(at(7).needsPush(at(6), 1.seconds))
    }

    /** The system shows only what the rules of the item allow (#1810). */
    @Test
    fun aCourseOffersOnlyWhatTheViewerMayDo() {
        fun course(seeking: ViewerSeeking) = snapshot(queueSize = 3, queueIndex = 1, queueOrder = listOf(0, 1, 2))
            .copy(status = PlaybackStatus.Playing, media = MediaItem("a.mp4", viewerRules = ViewerRules(seeking)))
        fun MediaSessionState.offers() = listOf(canSeek, canSkipForward, hasNext, hasPrevious)
        val edge = Progress(position = 20.seconds, furthest = 20.seconds)
        assertEquals(listOf(true, false, false, true), course(ViewerSeeking.UpToFurthest).toMediaSessionState(edge).offers())
        assertEquals(listOf(true, true, false, true), course(ViewerSeeking.UpToFurthest).toMediaSessionState(edge.copy(position = 5.seconds)).offers())
        val seen = Progress(position = 20.seconds, furthest = 60.seconds)
        assertEquals(listOf(true, true, true, true), course(ViewerSeeking.UpToFurthest).toMediaSessionState(seen).offers())
        assertEquals(listOf(false, false, false, false), course(ViewerSeeking.Nowhere).toMediaSessionState(edge).offers())
        assertEquals(listOf(false, false, true, true), course(ViewerSeeking.Nowhere).toMediaSessionState(seen).offers())
        assertEquals(listOf(true, true, true, true), course(ViewerSeeking.Anywhere).toMediaSessionState(edge).offers())
    }

    /** A radio station's song is the title, and the station moves to the artist line (#423). */
    @Test
    fun aStationsSongIsTheTitleAndTheStationItsArtist() {
        val radio = MediaItem(uri = "https://fm.test/live", title = "Jazz FM")
        val playing = snapshot(media = radio, metadata = mapOf("StreamTitle" to "Miles - So What", "icy-name" to "Jazz 24")).toMediaSessionState(Progress())
        assertEquals("Miles - So What", playing.title)
        assertEquals("Jazz FM", playing.artist)
        val unnamed = snapshot(media = MediaItem(uri = "https://fm.test/live"), metadata = mapOf("StreamTitle" to "Song", "icy-name" to "Jazz 24"))
        assertEquals("Jazz 24", unnamed.toMediaSessionState(Progress()).artist, "a station the item names nothing takes its own name")
        val between = snapshot(media = radio, metadata = mapOf("icy-name" to "Jazz 24")).toMediaSessionState(Progress())
        assertEquals("Jazz FM", between.title, "with no song the item's title stands")
    }

    @Test
    fun `a paused player early in a two item queue`() {
        val state = snapshot(queueSize = 2, queueIndex = 0, queueOrder = listOf(0, 1))
            .toMediaSessionState(Progress(position = 12.seconds))
        assertFalse(state.playing)
        assertEquals(12.seconds, state.position)
        assertEquals(60.seconds, state.duration)
        assertTrue(state.hasNext)
        assertFalse(state.hasPrevious)
    }

    @Test
    fun `the last item has no next unless the whole queue loops`() {
        val at = snapshot(queueSize = 2, queueIndex = 1, queueOrder = listOf(0, 1))
        assertFalse(at.toMediaSessionState(Progress()).hasNext)
        assertTrue(at.copy(loop = LoopMode.All).toMediaSessionState(Progress()).hasNext)
    }

    @Test
    fun `next and previous follow the play order and not the list order`() {
        // Shuffled to 1, 0. Sitting on list item 1 is the FIRST thing being heard, so nothing is before it.
        val state = snapshot(queueSize = 2, queueIndex = 1, queueOrder = listOf(1, 0))
            .toMediaSessionState(Progress())
        assertTrue(state.hasNext)
        assertFalse(state.hasPrevious)
    }

    @Test
    fun `no queue means no next and no previous`() {
        val state = snapshot().toMediaSessionState(Progress())
        assertFalse(state.hasNext)
        assertFalse(state.hasPrevious)
    }

    @Test
    fun `the container's tags become the title the artist and the album`() {
        val state = snapshot(
            metadata = mapOf("TITLE" to "A Holiday", "artist" to "Someone", "album" to "Ours"),
        ).toMediaSessionState(Progress())
        assertEquals("A Holiday", state.title)
        assertEquals("Someone", state.artist)
        assertEquals("Ours", state.album)
    }

    @Test
    fun `a file with no title tag falls back to its name`() {
        assertEquals("holiday.mkv", snapshot().toMediaSessionState(Progress()).title)
    }

    @Test
    fun `a blank tag is not a title`() {
        assertEquals(
            "holiday.mkv",
            snapshot(metadata = mapOf("title" to "   ")).toMediaSessionState(Progress()).title,
        )
    }

    @Test
    fun `the album artist stands in when there is no artist`() {
        val state = snapshot(metadata = mapOf("album_artist" to "A Band")).toMediaSessionState(Progress())
        assertEquals("A Band", state.artist)
    }

    @Test
    fun theNumberOfTheSongComesFromItsTagOrTheCueSheetInTheFile() {
        fun number(metadata: Map<String, String>, item: MediaItem) =
            PlayerSnapshot(metadata = metadata, media = item).toMediaSessionState(Progress()).trackNumber
        assertEquals(3, number(mapOf("track" to "3/12"), MediaItem("a.mp3")))
        assertEquals(null, number(mapOf("track" to "A1"), MediaItem("a.mp3")))
        val sheet = "FILE \"x\" WAVE\nTRACK 07 AUDIO\nINDEX 01 00:00:00\nTRACK 08 AUDIO\nINDEX 01 01:00:00\n"
        val tags = mapOf("CUESHEET" to sheet, "track" to "1")
        assertEquals(8, number(tags, MediaItem("a.flac", clip = MediaClip(60.seconds))))
        assertEquals(null, number(tags, MediaItem("a.flac", clip = MediaClip(61.seconds))))
    }

    @Test
    fun theItemsOwnTitleArtistAndAlbumWinOverTheTags() {
        val state = snapshot(
            metadata = mapOf("title" to "Tag title", "artist" to "Tag artist", "album" to "Tag album"),
            media = MediaItem(uri = "/films/holiday.mkv", title = "Lesson 3", artist = "Maths", album = "Grade 6"),
        ).toMediaSessionState(Progress())
        assertEquals("Lesson 3", state.title)
        assertEquals("Maths", state.artist)
        assertEquals("Grade 6", state.album)
    }

    @Test
    fun anItemWithoutItsOwnNamesStillReadsTheTags() {
        val state = snapshot(
            metadata = mapOf("title" to "Tag title", "artist" to "Tag artist"),
            media = MediaItem(uri = "/films/holiday.mkv", album = "Grade 6"),
        ).toMediaSessionState(Progress())
        assertEquals("Tag title", state.title)
        assertEquals("Tag artist", state.artist)
        assertEquals("Grade 6", state.album)
    }

    @Test
    fun aSignedUrlWithNoTagsShowsItsFileNameWithoutTheSignature() {
        val signed = MediaItem(uri = "https://storage.example/lessons/lesson-3.mp4?X-Goog-Signature=SECRET")
        assertEquals("lesson-3.mp4", snapshot(media = signed).toMediaSessionState(Progress()).title)
    }

    private fun phaseOf(status: PlaybackStatus) = snapshot(status = status).toMediaSessionState(Progress()).phase

    @Test
    fun `playing and paused are their own phases`() {
        assertEquals(MediaSessionPhase.Playing, phaseOf(PlaybackStatus.Playing))
        assertEquals(MediaSessionPhase.Paused, phaseOf(PlaybackStatus.Paused))
        assertTrue(snapshot(status = PlaybackStatus.Playing).toMediaSessionState(Progress()).playing)
        assertFalse(snapshot(status = PlaybackStatus.Paused).toMediaSessionState(Progress()).playing)
    }

    @Test
    fun `opening and buffering are the buffering phase and neither is playing`() {
        for (status in listOf(PlaybackStatus.Opening, PlaybackStatus.Buffering)) {
            assertEquals(MediaSessionPhase.Buffering, phaseOf(status), "$status")
            assertFalse(snapshot(status = status).toMediaSessionState(Progress()).playing, "$status")
        }
    }

    @Test
    fun `idle ended and failed are all stopped`() {
        for (status in listOf(PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed)) {
            assertEquals(MediaSessionPhase.Stopped, phaseOf(status), "$status")
        }
    }

    @Test
    fun aQueueThatWaitsAtAnItemsEndIsPaused() {
        val items = listOf(MediaItem("one.mkv"), MediaItem("two.mkv"))
        fun phaseAt(index: Int) = snapshot().copy(status = PlaybackStatus.Ended, queue = items, queueOrder = listOf(0, 1), queueIndex = index, pauseAtItemEnd = true)
            .toMediaSessionState(Progress()).phase
        assertEquals(MediaSessionPhase.Paused, phaseAt(0))
        assertEquals(MediaSessionPhase.Stopped, phaseAt(1))
    }

    @Test
    fun theSilenceBeforeARepeatedItemStartsAgainIsPaused() {
        val silent = snapshot().copy(status = PlaybackStatus.Ended, pauseReason = PauseReason.LoopRounds, resumesByItself = true)
        assertEquals(MediaSessionPhase.Paused, silent.toMediaSessionState(Progress()).phase)
    }

    @Test
    fun `a file with a picture says so and a song does not`() {
        assertFalse(snapshot().toMediaSessionState(Progress()).hasVideo)
        val film = snapshot().copy(videoSize = VideoSize(1920, 1080))
        assertTrue(film.toMediaSessionState(Progress()).hasVideo)
        assertTrue(film.toMediaSessionState(Progress()).metadata().hasVideo)
    }

    @Test
    fun `a live stream carries no duration`() {
        val live = snapshot().copy(duration = null, seekable = false)
        val state = live.toMediaSessionState(Progress())
        assertNull(state.duration)
        assertFalse(state.canSeek)
    }

    /** Only a live stream is live: an item that opens and a file of no stated length are not (#1319). */
    @Test
    fun onlyALiveStreamIsLive() {
        val opening = snapshot(status = PlaybackStatus.Opening).copy(duration = null, seekable = false)
        assertFalse(opening.toMediaSessionState(Progress()).live, "an item that opens")
        val cutOff = snapshot(status = PlaybackStatus.Playing).copy(duration = null)
        assertFalse(cutOff.toMediaSessionState(Progress()).live, "a file that states no length")
        val radio = cutOff.copy(seekable = false)
        assertTrue(radio.toMediaSessionState(Progress()).live, "a radio station")
        val window = Progress(liveWindow = LiveWindow(0.seconds, 60.seconds))
        assertTrue(cutOff.toMediaSessionState(window).metadata().live, "a stream with a window")
        assertFalse(snapshot().toMediaSessionState(Progress()).live, "a film")
    }

    @Test
    fun anItemThatOpensKeepsTheKindOfTheOneBefore() {
        val film = snapshot(status = PlaybackStatus.Playing).copy(videoSize = VideoSize(1920, 1080)).toMediaSessionState(Progress())
        val opening = snapshot(status = PlaybackStatus.Opening)
        assertTrue(opening.toMediaSessionState(Progress(), film).hasVideo)
        assertFalse(opening.toMediaSessionState(Progress(), previous = null).hasVideo)
        assertFalse(opening.copy(status = PlaybackStatus.Paused).toMediaSessionState(Progress(), film).hasVideo, "a song once it is open")
    }

    @Test
    fun `the metadata half ignores a position that moved`() {
        val at = snapshot(metadata = mapOf("title" to "A Holiday"))
        val early = at.toMediaSessionState(Progress(position = 1.seconds)).metadata()
        val later = at.toMediaSessionState(Progress(position = 40.seconds)).metadata()
        assertEquals(early, later)
    }

    @Test
    fun `the metadata half notices a new title`() {
        val early = snapshot(metadata = mapOf("title" to "One")).toMediaSessionState(Progress()).metadata()
        val later = snapshot(metadata = mapOf("title" to "Two")).toMediaSessionState(Progress()).metadata()
        assertNotEquals(early, later)
    }

    /** A car marks the row that plays by the id the app gave the item (#1559). */
    @Test
    fun theSessionCarriesTheIdOfTheItem() {
        val state = PlayerSnapshot(media = MediaItem("film.mkv", id = "film-7")).toMediaSessionState(Progress())
        assertEquals("film-7", state.mediaId)
        assertEquals("film-7", state.metadata().mediaId)
        assertEquals(null, PlayerSnapshot(media = MediaItem("film.mkv")).toMediaSessionState(Progress()).mediaId)
    }
}
