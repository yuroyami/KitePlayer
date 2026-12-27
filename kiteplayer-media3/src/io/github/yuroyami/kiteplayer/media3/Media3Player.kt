package io.github.yuroyami.kiteplayer.media3

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import androidx.media3.common.MediaItem as Media3Item

/**
 * This player as the `Player` of AndroidX Media3 (#1301), for an app whose screens, media session and
 * statistics are built on that interface.
 *
 * ```kotlin
 * val player = KitePlayer()
 * playerView.player = player.asMedia3Player()
 * ```
 *
 * Both sides stay in use: what the app does through [KitePlayer] shows in the Media3 player, and the
 * other way round. `Player.release` closes the KitePlayer. The picture goes to the surface that Media3
 * hands over, and subtitles arrive as bitmap cues, laid out and styled by KitePlayer.
 *
 * What differs from ExoPlayer:
 *
 * - `setMediaItem` opens the item at once, paused, so `prepare` has nothing left to do. After an error,
 *   `prepare` opens the item again where it stopped.
 * - A track choice takes the overrides, the disabled track types and the largest video size and bitrate of
 *   `TrackSelectionParameters`. Its other constraints do nothing.
 * - Volume reaches 1. The louder values of [KitePlayer.setVolume] read as 1.
 * - Audio attributes, device volume, playlist metadata, timed metadata and advertisements have no equal here,
 *   and `getAvailableCommands` does not offer them. An advertisement of the stream itself plays, and shows as
 *   part of the item.
 *
 * Use every call on the thread of [looper], as with any Media3 player. Take one adapter for each player.
 *
 * @param looper the thread the Media3 player is used on, the main thread by default.
 * @param toMediaItem makes the item to open from the item Media3 was given, for request headers, a
 *        `MediaIoFactory` or anything else that Media3's item does not carry. The default takes the address,
 *        title, artist, album, clipping, media id and subtitle files; see [kiteMediaItem].
 * @param focusContext a context to take audio focus with, so a call or another app pauses or ducks the
 *        player, and it pauses when the headphones come out. Null, the default, takes none, as ExoPlayer does.
 */
public fun KitePlayer.asMedia3Player(
    looper: Looper = Looper.getMainLooper(),
    toMediaItem: (Media3Item) -> MediaItem = ::kiteMediaItem,
    focusContext: Context? = null,
): Player = Media3Adapter(KitePlayerDoor(this, focusContext), looper, toMediaItem)
