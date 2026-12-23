package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.availability
import io.github.yuroyami.kiteplayer.isAvailable
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The desktop session where the system has no media controls. It must never pretend to have some. */
class JvmMediaSessionTest {

    @Test
    fun aDesktopWithNoSessionBusSaysThatTheSessionIsUnavailable() = runBlocking {
        requireTestMedia(KitePlayer.isAvailable, "no desktop player: ${KitePlayer.availability}")
        val player = KitePlayer()
        try {
            KitePlayerMediaSession(player, channel = null).use { session ->
                assertFalse(session.isAvailable)
                assertNull(session.platformToken)
                session.setArtwork(null)
            }
        } finally {
            player.closeAndAwait()
        }
    }
}
