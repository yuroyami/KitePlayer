package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri

/**
 * One file of an item that plays several files as one film (#1686), for [MediaItem.parts]: the first disc of two, a recording
 * that a camera cut into pieces, or the films of a disc.
 */
public class MediaPart(
    /** Where the file is, as [MediaItem.uri] says it. */
    public val uri: String,
    /** The stretch of the file that plays, or null for all of it. */
    public val clip: MediaClip? = null,
    /**
     * The name of the part. It makes the part one chapter of the item. Without a name, the chapters inside the file are
     * chapters of the item.
     */
    public val title: String? = null,
    /** Reads the bytes through your own code, as [MediaItem.io] does. A factory: each open asks for a new reader. */
    public val io: MediaIoFactory? = null,
) {
    override fun equals(other: Any?): Boolean = this === other || other is MediaPart &&
        uri == other.uri && clip == other.clip && title == other.title && io == other.io

    override fun hashCode(): Int = 31 * (31 * (31 * uri.hashCode() + clip.hashCode()) + title.hashCode()) + io.hashCode()

    /** Without the secrets an address can hold, as [MediaItem.toString] is. */
    override fun toString(): String = "MediaPart(uri=${redactUri(uri)}, clip=$clip, title=$title, io=${io != null})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        clip: MediaClip? = this.clip,
        title: String? = this.title,
        io: MediaIoFactory? = this.io,
    ): MediaPart = MediaPart(uri, clip, title, io)
}
