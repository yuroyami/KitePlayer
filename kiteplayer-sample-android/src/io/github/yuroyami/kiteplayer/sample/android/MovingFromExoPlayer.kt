package io.github.yuroyami.kiteplayer.sample.android

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.media3.asMedia3Player
import io.github.yuroyami.kiteplayer.session.KitePlayerMediaSession
import io.github.yuroyami.kiteplayer.session.MediaNotificationOptions
import io.github.yuroyami.kiteplayer.session.attachMediaSession

// The Android examples of docs/from-exoplayer.md (#1547). `scripts/check-doc-examples.py` keeps them the same.

// example: background
/** The lock screen, the notification, the audio focus and the headphones. It closes with the player. */
fun playInBackground(player: KitePlayer, context: Context, @DrawableRes icon: Int): KitePlayerMediaSession =
    player.attachMediaSession(context, MediaNotificationOptions(smallIcon = icon))
// end

// example: both players
/** [exo] plays everything but the containers that it does not know. Both answer to the same screens. */
fun playerFor(context: Context, exo: Player, address: String): Player {
    val ending = address.substringBefore('?').substringAfterLast('.').lowercase()
    val player = if (ending in setOf("wmv", "rmvb", "iso", "m2ts")) KitePlayer().asMedia3Player(focusContext = context) else exo
    player.setMediaItem(MediaItem.fromUri(address))
    player.prepare()
    return player
}
// end
