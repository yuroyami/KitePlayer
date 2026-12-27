package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The player that an app's own tests use, which is the real engine on made-up media (#1631). */
class TestPlayerTest {

    private fun assertNear(expected: Duration, actual: Duration) =
        assertTrue((actual - expected).absoluteValue <= 200.milliseconds, "at $actual, expected about $expected")

    private val TestPlayer.status get() = player.state.value.status

    @Test
    fun aFilmPlaysToItsEndInTheTimeOfTheTest() = runTest {
        val test = TestPlayer(this)
        test.put("film", TestMedia(duration = 2.minutes))
        test.play(MediaItem("film"))
        test.run(30.seconds)
        assertEquals(PlaybackStatus.Playing, test.status)
        assertNear(30.seconds, test.player.position())
        assertEquals(2.minutes, test.player.state.value.duration)
        test.run(2.minutes)
        assertEquals(PlaybackStatus.Ended, test.status)
    }

    @Test
    fun theNextItemFollows() = runTest {
        val test = TestPlayer(this)
        test.otherMedia = TestMedia(duration = 10.seconds)
        test.play(MediaItem("one"), MediaItem("two"))
        test.run(5.seconds)
        assertEquals("one", test.player.state.value.media?.uri)
        test.run(8.seconds)
        assertEquals("two", test.player.state.value.media?.uri)
        assertEquals(listOf("one", "two"), test.opened.map { it.uri })
    }

    @Test
    fun aMissingFileSaysWhy() = runTest {
        val test = TestPlayer(this)
        test.put("gone", TestMedia(failsToOpen = SourceFailureReason.NotFound))
        test.play(MediaItem("gone"))
        test.run(1.seconds)
        assertEquals(PlaybackStatus.Failed, test.status)
        assertEquals(SourceFailureReason.NotFound, assertIs<PlaybackError.SourceUnavailable>(test.player.state.value.error).reason)
    }

    @Test
    fun aSlowOpenShowsThatItOpens() = runTest {
        val test = TestPlayer(this)
        test.put("slow", TestMedia(openTakes = 4.seconds))
        test.play(MediaItem("slow"))
        test.run(2.seconds)
        assertEquals(PlaybackStatus.Opening, test.status)
        test.run(3.seconds)
        assertEquals(PlaybackStatus.Playing, test.status)
    }

    @Test
    fun aPlayerWithNoDataBuffersAndGoesOn() = runTest {
        val test = TestPlayer(this)
        test.play(MediaItem("film"))
        test.run(5.seconds)
        test.waitsForData = true
        test.run(5.minutes)
        assertEquals(PlaybackStatus.Buffering, test.status)
        val stoodAt = test.player.position()
        test.waitsForData = false
        test.run(5.seconds)
        assertEquals(PlaybackStatus.Playing, test.status)
        assertTrue(test.player.position() > stoodAt)
    }

    @Test
    fun aFileThatBreaksPlaysUntilThere() = runTest {
        val test = TestPlayer(this)
        test.put("broken", TestMedia(failsAt = 8.seconds, failsWith = SourceFailureReason.NotAllowed))
        val events = mutableListOf<PlayerEvent>()
        backgroundScope.launch { test.player.events.collect { events += it } }
        test.play(MediaItem("broken"))
        test.run(30.seconds)
        assertEquals(PlaybackStatus.Failed, test.status, "$events")
        assertEquals(SourceFailureReason.NotAllowed, assertIs<PlaybackError.SourceUnavailable>(test.player.state.value.error).reason)
    }

    @Test
    fun tracksCanBeChosenAndSubtitlesShow() = runTest {
        val test = TestPlayer(this)
        val lines = List(20) { TestTrack.line(it.seconds, it.seconds + 900.milliseconds, "line $it") }
        test.put("film", TestMedia(tracks = listOf(TestTrack.video(1280, 720), TestTrack.audio("en"), TestTrack.audio("fr", title = "Commentaire"), TestTrack.subtitles(lines, "en"))))
        test.play(MediaItem("film"))
        test.run(1.seconds)
        val tracks = test.player.state.value.tracks
        assertEquals(listOf("en", "fr"), tracks.audio.map { it.language })
        val chosen = async {
            val _ = test.player.selectTrack(TrackKind.Audio, tracks.audio[1].id)
            val _ = test.player.selectTrack(TrackKind.Subtitle, tracks.subtitles.single().id)
        }
        test.run(4.5.seconds)
        chosen.await()
        assertEquals(tracks.audio[1].id, test.player.state.value.tracks.selectedAudio)
        assertEquals(listOf("line 5"), test.player.subtitleCues.value.map { (it as SubtitleCue.Text).plainText })
    }

    @Test
    fun aSeekLandsWhereItWasAsked() = runTest {
        val test = TestPlayer(this)
        test.put("film", TestMedia(duration = 2.hours))
        test.play(MediaItem("film"))
        test.run(2.seconds)
        test.player.requestSeek(1.hours)
        test.run(3.seconds)
        assertNear(1.hours + 3.seconds, test.player.position())
    }

    @Test
    fun aLiveStreamHasNoEnd() = runTest {
        val test = TestPlayer(this)
        test.put("live", TestMedia(duration = null))
        test.play(MediaItem("live"))
        test.run(20.seconds)
        assertEquals(PlaybackStatus.Playing, test.status)
        assertEquals(null, test.player.state.value.duration)
        assertEquals(false, test.player.state.value.seekable)
    }

    // A test of a screen has no coroutine of its own, and moves the time from outside.
    @Test
    fun itWorksWithATimeThatTheTestHolds() {
        val time = TestScope()
        val test = TestPlayer(time)
        test.play(MediaItem("song"))
        test.run(10.seconds)
        assertNotEquals(PlaybackStatus.Failed, test.status)
        assertNear(10.seconds, test.player.position())
        test.player.close()
        test.run(1.seconds)
        assertEquals(PlaybackStatus.Idle, test.status)
    }

    @Test
    fun aSubtitleFileOfTheItemShowsItsLines() = runTest {
        val test = TestPlayer(this)
        val file = MediaIo.ofBytes("1\n00:00:01,000 --> 00:00:09,000\nHello\n\n".encodeToByteArray())
        test.play(MediaItem("film", externalSubtitles = listOf(SubtitleSource("memory://a.srt", io = file))))
        test.run(1.seconds)
        val row = test.player.state.value.tracks.subtitles.single { it.id.value < 0 }.id
        backgroundScope.launch { test.player.selectTrack(TrackKind.Subtitle, row) }
        test.run(2.seconds)
        assertEquals(listOf("Hello"), test.player.subtitleCues.value.map { (it as SubtitleCue.Text).plainText })
    }
}
