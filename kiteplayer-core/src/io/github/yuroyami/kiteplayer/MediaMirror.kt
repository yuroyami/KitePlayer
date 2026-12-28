package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri

/**
 * Another address of the same film (#1743), for [MediaItem.mirrors]: a copy on a second server, or the film in another format.
 *
 * Nothing of the item's own address goes to this one, so a login in [MediaItem.headers] never reaches another server. Give
 * [headers] here when this server needs them too.
 */
public class MediaMirror(
    /** Where the copy is, as [MediaItem.uri] says it. */
    public val uri: String,
    /** The headers of requests to this address. */
    public val headers: Map<String, String> = emptyMap(),
    /** See [MediaItem.formatHint]. */
    public val formatHint: String? = null,
    /** See [MediaItem.openOptions]. */
    @property:KitePlayerLowLevelApi
    public val openOptions: Map<String, String> = emptyMap(),
    /** Reads the bytes through your own code, as [MediaItem.io] does. */
    public val io: MediaIoFactory? = null,
) {
    @OptIn(KitePlayerLowLevelApi::class)
    override fun equals(other: Any?): Boolean = this === other || other is MediaMirror &&
        uri == other.uri && headers == other.headers && formatHint == other.formatHint && openOptions == other.openOptions && io == other.io

    @OptIn(KitePlayerLowLevelApi::class)
    override fun hashCode(): Int =
        31 * (31 * (31 * (31 * uri.hashCode() + headers.hashCode()) + formatHint.hashCode()) + openOptions.hashCode()) + io.hashCode()

    /** Without its secrets, as [MediaItem.toString] is. */
    @OptIn(KitePlayerLowLevelApi::class)
    override fun toString(): String =
        "MediaMirror(uri=${redactUri(uri)}, headers=${headers.keys}, formatHint=$formatHint, openOptions=${openOptions.keys}, io=${io != null})"

    /** Returns a copy of this value with the given properties replaced. */
    @OptIn(KitePlayerLowLevelApi::class)
    public fun copy(
        uri: String = this.uri,
        headers: Map<String, String> = this.headers,
        formatHint: String? = this.formatHint,
        openOptions: Map<String, String> = this.openOptions,
        io: MediaIoFactory? = this.io,
    ): MediaMirror = MediaMirror(uri, headers, formatHint, openOptions, io)
}
