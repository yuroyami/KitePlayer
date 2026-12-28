package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The count of the players that are not closed (#1816). */
class OpenPlayersTest {
    private object NoMedia : MediaBackend {
        override suspend fun open(media: MediaItem): BackendSession = error("opens nothing")
    }

    private object NoOutput : OutputBackend {
        override val clock: MonotonicClock get() = MonotonicClock.System
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String get() = "none"
            override suspend fun create(): AudioSink = error("no sound")
        }
    }

    @Test
    fun aPlayerCountsUntilItsClose() = runTest {
        val before = KitePlayer.openPlayers
        val one = KitePlayer.create(PlayerConfig(backends = Backends(NoMedia, NoOutput)))
        val two = KitePlayer.create(PlayerConfig(backends = Backends(NoMedia, NoOutput)))
        assertEquals(before + 2, KitePlayer.openPlayers)
        one.close()
        one.close()
        assertEquals(before + 1, KitePlayer.openPlayers)
        two.closeAndAwait()
        assertEquals(before, KitePlayer.openPlayers)
    }
}
