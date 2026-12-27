package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The view model of docs/testing.md and its two tests, word for word (#1631). */
class TestingGuideTest {

    class FilmViewModel(private val player: KitePlayer, private val scope: CoroutineScope) {
        val message: Flow<String?> = player.state.map { state ->
            when (val error = state.error) {
                null -> if (state.status == PlaybackStatus.Buffering) "Loading" else null
                is PlaybackError.SourceUnavailable ->
                    if (error.reason == SourceFailureReason.NotFound) "This film is gone" else "No connection"
                else -> "This film cannot be played"
            }
        }

        fun show(address: String) {
            scope.launch {
                try {
                    player.open(MediaItem(address))
                    player.play()
                } catch (_: PlaybackException) {
                    // The state says it too.
                }
            }
        }
    }

    @Test
    fun aMissingFilmSaysSo() = runTest {
        val test = TestPlayer(this)
        test.put("https://cdn.example/film.mp4", TestMedia(failsToOpen = SourceFailureReason.NotFound))
        val model = FilmViewModel(test.player, backgroundScope)

        model.show("https://cdn.example/film.mp4")
        test.run(1.seconds)

        assertEquals("This film is gone", model.message.first())
    }

    @Test
    fun aSlowNetworkSaysThatItLoads() = runTest {
        val test = TestPlayer(this)
        val model = FilmViewModel(test.player, backgroundScope)
        model.show("https://cdn.example/film.mp4")
        test.run(10.seconds)

        test.waitsForData = true
        // The player first plays what it read ahead.
        test.run(5.minutes)
        assertEquals("Loading", model.message.first())
    }
}
