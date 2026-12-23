package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.TrackKind

/** What a view asks of a television that can change its refresh rate (#1446). */
internal sealed interface DisplayWish {
    /** The mode the viewer chose. */
    data object Own : DisplayWish

    /** The mode the television is in, because what plays next is not known yet. */
    data object Keep : DisplayWish

    /** A mode for a video of [frameRate] pictures a second, [width] by [height]. */
    data class Match(val frameRate: Float, val width: Int, val height: Int) : DisplayWish
}

/**
 * The mode for what [player] plays. An item that opens keeps the mode, because a queue of films of one
 * rate must not change it twice between two of them. A video that states no rate, and music, leave the
 * television as the viewer set it.
 */
internal fun displayWish(player: PlayerSnapshot): DisplayWish = when (player.status) {
    PlaybackStatus.Opening -> DisplayWish.Keep
    PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> DisplayWish.Own
    PlaybackStatus.Paused, PlaybackStatus.Playing, PlaybackStatus.Buffering -> {
        val track = player.tracks.selectedTrack(TrackKind.Video)
        val rate = track?.frameRate?.takeIf { it.isFinite() && it in RATES }
        val size = player.videoSize ?: track?.videoSize
        if (rate == null || size == null || size.width <= 0 || size.height <= 0) {
            DisplayWish.Own
        } else {
            DisplayWish.Match(rate.toFloat(), size.width, size.height)
        }
    }
}

/** What a stream can state and a television can show. A still picture has less, and a broken file more. */
private val RATES = 10.0..240.0

/** Pauses a player while the television changes its mode, and plays it on afterwards (#1446). */
internal class ModeSwitchHold(
    private val playRequested: () -> Boolean,
    private val transportMark: () -> Long,
    private val pause: () -> Unit,
    private val play: () -> Unit,
) {
    private var pausedAt: Long? = null

    /** The screen goes black. */
    fun began() {
        if (pausedAt != null || !playRequested()) return
        pause()
        pausedAt = transportMark()
    }

    /** The picture is back. A play or a pause that somebody asked for in between stands. */
    fun ended() {
        val mark = pausedAt ?: return
        pausedAt = null
        if (transportMark() == mark) play()
    }
}
