package io.github.yuroyami.kiteplayer

import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The cleaner of Kotlin/Native notices a player that nobody closed (#1816). */
@OptIn(NativeRuntimeApi::class)
class DroppedPlayerNativeTest {

    private fun make(close: Boolean) {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(NoBackend, NoOutput)))
        if (close) player.close()
    }

    private fun collectUntil(count: Int): Boolean {
        val start = TimeSource.Monotonic.markNow()
        while (start.elapsedNow() < 10.seconds) {
            GC.collect()
            if (KitePlayer.openPlayers == count) return true
        }
        return false
    }

    @Test
    fun aDroppedPlayerClosesItself() {
        val before = KitePlayer.openPlayers
        make(close = true)
        assertEquals(before, KitePlayer.openPlayers)
        make(close = false)
        assertTrue(collectUntil(before), "the player that nobody holds stays open")
    }

    private object NoBackend : io.github.yuroyami.kiteplayer.spi.MediaBackend {
        override suspend fun open(media: MediaItem) = error("opens nothing")
    }

    private object NoOutput : io.github.yuroyami.kiteplayer.spi.OutputBackend {
        override val clock: MonotonicClock get() = MonotonicClock.System
        override val audioSink = object : io.github.yuroyami.kiteplayer.spi.AudioSinkFactory {
            override val name: String get() = "none"
            override suspend fun create(): io.github.yuroyami.kiteplayer.spi.AudioSink = error("no sound")
        }
    }
}
