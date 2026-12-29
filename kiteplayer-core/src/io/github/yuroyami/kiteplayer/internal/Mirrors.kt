@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError

/** Which address of which item is in use, and how many failed one after the other (#1743). 0 is the item's own address. */
internal class MirrorInUse(val key: String, val index: Int, val failed: Int)

/** What tells an item with mirrors from another. */
internal fun mirrorKeyOf(item: MediaItem): String = item.id ?: item.uri

/** This item at its address number [index], where 0 is its own. Nothing of one address goes to another. */
internal fun MediaItem.atMirror(index: Int): MediaItem {
    // Each file of an item of several has its own reader, and the item's has none to read (#1686).
    if (parts.isNotEmpty()) return if (io == null) this else copy(io = null)
    val mirror = mirrors.getOrNull(index - 1) ?: return this
    return copy(uri = mirror.uri, headers = mirror.headers, formatHint = mirror.formatHint, openOptions = mirror.openOptions, io = mirror.io)
}

/** Whether another address can cure this error. The player's own setup and its outputs fail at every address. */
internal val PlaybackError.mirrorMayCure: Boolean
    get() = when (this) {
        is PlaybackError.SourceUnavailable, is PlaybackError.SourceStalled, is PlaybackError.SchemeUnsupported,
        is PlaybackError.SourceNotSeekable, is PlaybackError.DrmUnsupported, is PlaybackError.DrmKeyMissing,
        is PlaybackError.NotDownloaded, is PlaybackError.NotMedia, is PlaybackError.NoPlayableStream, is PlaybackError.DecoderFailed,
        -> true
        else -> false
    }
