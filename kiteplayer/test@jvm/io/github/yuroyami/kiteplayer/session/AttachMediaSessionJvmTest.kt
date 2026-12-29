@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.availability
import io.github.yuroyami.kiteplayer.isAvailable
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlin.test.Test
import kotlin.test.assertEquals

/** Shared code gets one call per platform, whether or not this desktop has media controls. */
class AttachMediaSessionJvmTest {

    @Test
    fun theDesktopSessionIsAvailableOnlyWithASessionBus() {
        requireTestMedia(KitePlayer.isAvailable, "no desktop player: ${KitePlayer.availability}")
        KitePlayer().use { player ->
            player.attachMediaSession().use { session ->
                val bus = DBusSessionBus.connect()?.also { it.close() }
                assertEquals(bus != null, session.isAvailable)
            }
        }
    }
}
