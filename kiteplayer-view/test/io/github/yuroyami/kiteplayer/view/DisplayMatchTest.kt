package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.Tracks
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which mode an Apple TV is asked for (#1446). The call itself needs a television. */
class DisplayMatchTest {

    private fun film(rate: Double?, status: PlaybackStatus = PlaybackStatus.Playing): PlayerSnapshot {
        val track = TrackInfo(id = TrackId(0), kind = TrackKind.Video, codec = "h264", frameRate = rate, videoSize = VideoSize(1920, 1080))
        return PlayerSnapshot(status = status, tracks = Tracks(all = listOf(track), selectedVideo = TrackId(0)), videoSize = VideoSize(1920, 1080))
    }

    @Test
    fun aFilmAsksForItsOwnRate() {
        assertEquals(DisplayWish.Match(23.976f, 1920, 1080), displayWish(film(23.976)))
        assertEquals(DisplayWish.Match(50f, 1920, 1080), displayWish(film(50.0, PlaybackStatus.Buffering)))
        assertEquals(DisplayWish.Match(25f, 1920, 1080), displayWish(film(25.0, PlaybackStatus.Paused)))
    }

    @Test
    fun theModeStaysWhileTheNextItemOpensAndGoesBackAtTheEnd() {
        assertEquals(DisplayWish.Keep, displayWish(film(24.0, PlaybackStatus.Opening)))
        for (status in listOf(PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed)) {
            assertEquals(DisplayWish.Own, displayWish(film(24.0, status)), "$status")
        }
    }

    @Test
    fun aVideoOfNoKnownRateAndMusicAskForNothing() {
        for (rate in listOf(null, 0.0, Double.NaN, 1.0, 1000.0)) assertEquals(DisplayWish.Own, displayWish(film(rate)), "$rate")
        assertEquals(DisplayWish.Own, displayWish(PlayerSnapshot(status = PlaybackStatus.Playing)))
    }

    @Test
    fun thePlayerWaitsForTheTelevisionAndAPressInBetweenWins() {
        val calls = mutableListOf<String>()
        var mark = 0L
        var requested = true
        val hold = ModeSwitchHold({ requested }, { mark }, { calls += "pause"; mark++; requested = false }, { calls += "play"; mark++; requested = true })
        hold.ended()
        assertEquals(emptyList(), calls, "nothing began")
        hold.began()
        hold.began()
        hold.ended()
        assertEquals(listOf("pause", "play"), calls)

        hold.began()
        mark++ // The viewer pressed pause while the screen was black.
        hold.ended()
        assertEquals(listOf("pause", "play", "pause"), calls)

        requested = false
        hold.began()
        hold.ended()
        assertEquals(3, calls.size, "a paused player stays paused")
    }
}
