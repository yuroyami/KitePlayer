package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * What a lock screen and the controls call the present item: a radio station's song, then the item's own
 * title, then the title tag of the file, then the file name. Null with nothing open.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
@JvmSynthetic
public fun PlayerSnapshot.itemTitle(): String? = tag("StreamTitle") ?: media?.title ?: tag("title") ?: media?.label

/** Who plays the present item, or for a radio station the name of the station while its song is the title (#423). */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
@JvmSynthetic
public fun PlayerSnapshot.itemArtist(): String? = if (tag("StreamTitle") != null) {
    media?.title ?: tag("icy-name") ?: media?.artist
} else {
    media?.artist ?: tag("artist") ?: tag("album_artist")
}

/** The album of the present item. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
@JvmSynthetic
public fun PlayerSnapshot.itemAlbum(): String? = media?.album ?: tag("album")

/** The number of the present song on its album, from the cue sheet in the file (#1882) or else from its tag, such as `3/12`. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
@JvmSynthetic
public fun PlayerSnapshot.itemTrackNumber(): Int? {
    media?.takeIf { it.clip != null }?.let { return songNumberInside(metadata, it) }
    return tag("track")?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it > 0 }
}

/** Container tags are written in whatever case the muxer felt like, so match without it. */
private fun PlayerSnapshot.tag(name: String): String? =
    metadata.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.takeIf { it.isNotBlank() }
