package io.github.yuroyami.kiteplayer.session

import android.media.MediaDescription
import android.media.browse.MediaBrowser
import android.net.Uri
import android.os.Bundle
import io.github.yuroyami.kiteplayer.KiteLog

/**
 * How a [LibraryNode] reads in Android's media browser, as plain values a host test can check.
 * The extra keys are the ones Android Auto and Android Automotive read; androidx Media3 names them
 * in `MediaConstants`. They are set on the framework types, so no androidx library is needed.
 */
internal object LibraryKeys {
    const val STYLE_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
    const val STYLE_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
    const val STYLE_LIST = 1
    const val STYLE_GRID = 2
    const val GROUP_TITLE = "android.media.browse.CONTENT_STYLE_GROUP_TITLE_HINT"
    const val EXPLICIT = "android.media.IS_EXPLICIT"
    const val PRESENT = 1L
    const val COMPLETION_STATUS = "android.media.extra.PLAYBACK_STATUS"
    const val NOT_PLAYED = 0
    const val PARTLY_PLAYED = 1
    const val FULLY_PLAYED = 2
    const val COMPLETION_PERCENTAGE = "androidx.media.MediaItem.Extras.COMPLETION_PERCENTAGE"
    const val ROOT_CHILDREN_LIMIT = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_LIMIT"
    const val ROOT_CHILDREN_FLAGS = "androidx.media.MediaBrowserCompat.Extras.KEY_ROOT_CHILDREN_SUPPORTED_FLAGS"
    const val ART_SIZE = "android.media.extras.MEDIA_ART_SIZE_HINT_PIXELS"

    /** What a car shows at the top level when it says nothing: four folders. */
    const val DEFAULT_ROOT_LIMIT = 4
}

/** The extras of [node]: an Int, a Long, a Double or a String per key. */
internal fun libraryExtras(node: LibraryNode): Map<String, Any> = buildMap {
    node.childrenStyle?.let { style ->
        val value = when (style) {
            LibraryStyle.List -> LibraryKeys.STYLE_LIST
            LibraryStyle.Grid -> LibraryKeys.STYLE_GRID
        }
        put(LibraryKeys.STYLE_BROWSABLE, value)
        put(LibraryKeys.STYLE_PLAYABLE, value)
    }
    node.groupTitle?.let { put(LibraryKeys.GROUP_TITLE, it) }
    if (node.explicit) put(LibraryKeys.EXPLICIT, LibraryKeys.PRESENT)
    node.progress?.let { progress ->
        when {
            progress <= 0.0 -> put(LibraryKeys.COMPLETION_STATUS, LibraryKeys.NOT_PLAYED)
            progress >= 1.0 -> put(LibraryKeys.COMPLETION_STATUS, LibraryKeys.FULLY_PLAYED)
            else -> {
                put(LibraryKeys.COMPLETION_STATUS, LibraryKeys.PARTLY_PLAYED)
                put(LibraryKeys.COMPLETION_PERCENTAGE, progress)
            }
        }
    }
}

/** The media browser flags of [node]. */
internal fun libraryFlags(node: LibraryNode): Int {
    var flags = 0
    if (node.browsable) flags = flags or MediaBrowser.MediaItem.FLAG_BROWSABLE
    if (node.playable) flags = flags or MediaBrowser.MediaItem.FLAG_PLAYABLE
    return flags
}

/** [uri] when a car can draw it: a `content:` or `android.resource:` address. Null otherwise. */
internal fun libraryArtwork(uri: String?): String? {
    if (uri == null) return null
    val scheme = uri.substringBefore(':', missingDelimiterValue = "").lowercase()
    return if (scheme == "content" || scheme == "android.resource") uri else null
}

/** What a car's root hints ask for, as plain values. */
internal class LibraryHints(val rootChildrenLimit: Int?, val rootChildrenFlags: Int?, val artSizePx: Int?)

/**
 * The request for the children of [parentId], from the hints of the car that asks. The top level
 * follows the car's limit and flags; with no hints at all it is four folders. Every level takes
 * the car's picture size.
 */
internal fun libraryRequestFor(parentId: String, hints: LibraryHints?): LibraryRequest {
    val side = hints?.artSizePx?.takeIf { it >= 1 }
    if (parentId != MediaLibrary.ROOT_ID) return LibraryRequest(artworkSidePx = side)
    if (hints == null) return LibraryRequest(limit = LibraryKeys.DEFAULT_ROOT_LIMIT, foldersOnly = true)
    val limit = hints.rootChildrenLimit?.takeIf { it >= 1 } ?: Int.MAX_VALUE
    val foldersOnly = hints.rootChildrenFlags?.let { it and MediaBrowser.MediaItem.FLAG_PLAYABLE == 0 } ?: false
    return LibraryRequest(limit = limit, foldersOnly = foldersOnly, artworkSidePx = side)
}

/** The hints a car sent, read from its bundle. */
internal fun libraryHints(bundle: Bundle?): LibraryHints? {
    if (bundle == null) return null
    fun int(key: String): Int? = if (bundle.containsKey(key)) bundle.getInt(key) else null
    return LibraryHints(int(LibraryKeys.ROOT_CHILDREN_LIMIT), int(LibraryKeys.ROOT_CHILDREN_FLAGS), int(LibraryKeys.ART_SIZE))
}

/** [node] as the framework's media item. */
internal fun libraryMediaItem(node: LibraryNode): MediaBrowser.MediaItem {
    val extras = Bundle()
    for ((key, value) in libraryExtras(node)) {
        when (value) {
            is Int -> extras.putInt(key, value)
            is Long -> extras.putLong(key, value)
            is Double -> extras.putDouble(key, value)
            is String -> extras.putString(key, value)
        }
    }
    val artwork = libraryArtwork(node.artworkUri)
    if (node.artworkUri != null && artwork == null) {
        KiteLog.log("MediaLibrary", "the artwork of ${node.id} is not a content: or android.resource: address, so the car shows none")
    }
    val description = MediaDescription.Builder()
        .setMediaId(node.id)
        .setTitle(node.title)
        .setSubtitle(node.subtitle)
        .setIconUri(artwork?.let(Uri::parse))
        .setExtras(extras)
        .build()
    return MediaBrowser.MediaItem(description, libraryFlags(node))
}
