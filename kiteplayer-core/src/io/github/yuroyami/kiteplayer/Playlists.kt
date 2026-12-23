package io.github.yuroyami.kiteplayer

/**
 * Playlist files read into queue items (#490): the M3U lists people keep their music in and other
 * players export, PLS lists, XSPF lists, and cue sheets.
 *
 * - M3U and M3U8 that are not HLS, which always carries `#EXT-X-` tags: each line that is not a
 *   comment names an item. `#EXTINF` gives the title of the item after it, `#EXTART` and `#EXTALB`
 *   its artist and album, and `#EXTVLCOPT` lines for `http-referrer` and `http-user-agent` its
 *   `Referer` and `User-Agent` headers, as IPTV lists write them. Headers written behind a bar in
 *   the address, `https://host/a.m3u8|User-Agent=Box&Referer=...`, are read as headers too.
 *   [entries] also gives the logo, the group and the other attributes of each channel.
 * - PLS: the `FileN` entries in their number order, with their `TitleN`.
 * - XSPF: each `<track>`'s first `<location>`, with its `<title>`, `<creator>` and `<album>`.
 * - A cue sheet (#456): each audio track as an item of its file with a [MediaClip], from its
 *   `INDEX 01` to the next track's `INDEX 01`, so a pregap plays once, at the end of the track
 *   before it, and the tracks of one file meet with no gap, with its `TITLE` and `PERFORMER` and the sheet's `TITLE` as its album. So an
 *   album ripped to one file with its `.cue` plays as its tracks.
 *
 * A relative address is resolved against the list's own: a path beside a list on disk, with the
 * backslashes of a list written on Windows read as separators, and an address beside a list on a
 * server. A `file://` address becomes the path it names. The text is read as it is given; see
 * [KitePlayer.readPlaylist] for a list's bytes.
 */
public object Playlists {

    /**
     * The items [text] names, its relative addresses resolved against [base], the list's own
     * address. Null when [text] is no playlist this reads, an HLS playlist included, which plays as
     * one item. An empty PLS or XSPF list is an empty list.
     */
    public fun parse(text: String, base: String): List<MediaItem>? =
        io.github.yuroyami.kiteplayer.internal.PlaylistText.parse(text, base)

    /**
     * [parse], with what an IPTV list says about each channel (#1258): the attributes of its
     * `#EXTINF` line, such as `tvg-id`, `tvg-logo` and `group-title`, the group of an `#EXTGRP` line
     * as `group-title`, and each `#KODIPROP` line under its own name.
     */
    public fun entries(text: String, base: String): List<PlaylistEntry>? =
        io.github.yuroyami.kiteplayer.internal.PlaylistText.entries(text, base)

    /**
     * Where [entry], an address a playlist at [base] names, points: an address beside a list on a
     * server resolved as RFC 3986 says, and a path beside a list on disk, as [parse] resolves every
     * entry. An address with a scheme of its own stands, except a `file://` one, which becomes the
     * path it names. For a caller that reads a playlist [parse] does not, such as an HLS master
     * playlist whose backup variants it wants to open (#440).
     */
    public fun resolve(base: String, entry: String): String =
        io.github.yuroyami.kiteplayer.internal.playlistAddress(base, entry)
}

/** One item of a playlist, and what the list says about it. See [Playlists.entries]. */
public class PlaylistEntry(
    public val item: MediaItem,
    /** The attributes by their names in lower case, or an empty map for a list that gives none. */
    public val attributes: Map<String, String> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlaylistEntry && item == other.item && attributes == other.attributes

    override fun hashCode(): Int = 31 * item.hashCode() + attributes.hashCode()

    override fun toString(): String = "PlaylistEntry(item=$item, attributes=$attributes)"
}

/**
 * A playlist that cannot become a queue: one that cannot be read, that is no playlist, that names
 * nothing, or that names itself, directly or through a list it names. [uri] is the list's address.
 *
 * No call throws this any more (#654). [KitePlayer.readPlaylist] and [KitePlayer.openPlaylist]
 * throw [PlaybackException], as every other call that fails does, with
 * [PlaybackError.SourceUnavailable] or [PlaybackError.NotMedia].
 */
@Deprecated(
    "readPlaylist and openPlaylist throw PlaybackException, with SourceUnavailable or NotMedia. Catch that instead.",
    ReplaceWith("PlaybackException", "io.github.yuroyami.kiteplayer.PlaybackException"),
)
public class PlaylistException(message: String, public val uri: String) : Exception(message)
