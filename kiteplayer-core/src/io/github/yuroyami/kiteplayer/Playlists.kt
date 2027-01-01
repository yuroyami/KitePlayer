package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri
import kotlin.time.Duration

/**
 * Playlist files read into queue items (#490): the M3U lists people keep their music in and other
 * players export, PLS lists, XSPF lists, and cue sheets.
 *
 * - M3U and M3U8 that are not HLS, which always carries `#EXT-X-` tags: each line that is not a
 *   comment names an item. `#EXTINF` gives the title of the item after it, `#EXTART` and `#EXTALB`
 *   its artist and album, and `#EXTVLCOPT` lines for `http-referrer` and `http-user-agent` its
 *   `Referer` and `User-Agent` headers, as IPTV lists write them. `start-time` and `stop-time` there, in seconds,
 *   are the [MediaClip] of the item, as VLC writes them. Headers written behind a bar in
 *   the address, `https://host/a.m3u8|User-Agent=Box&Referer=...`, are read as headers too.
 *   [entries] also gives the length, the picture, the group and the other attributes of each item.
 * - PLS: the `FileN` entries in their number order, with their `TitleN`.
 * - XSPF: each `<track>`'s first `<location>`, with its `<title>`, `<creator>` and `<album>`.
 * - JSPF, which is XSPF as JSON (#1880).
 * - ASX, WAX and WVX of Windows Media Player: the first `<Ref>` of each `<Entry>`, with its title, author and length.
 *   Tags in any case, tags that never close and an `&` with no escape are read, as these files have them.
 * - WPL and ZPL of Windows Media Player and Groove: each `<media src>` in order.
 * - The library or the list that iTunes exports as XML, in the order of the list, with the names and the length of each song.
 *   A song that is only on Apple's servers has no address and is left out.
 * - A cue sheet (#456): each audio track as an item of its file with a [MediaClip], from its
 *   `INDEX 01` to the next track's `INDEX 01`, so a pregap plays once, at the end of the track
 *   before it, and the tracks of one file meet with no gap, with its `TITLE` and `PERFORMER` and the sheet's `TITLE` as its album. So an
 *   album ripped to one file with its `.cue` plays as its tracks. [KitePlayer.readPlaylist] also takes the sound file
 *   itself when the sheet is inside it, in the tag `CUESHEET` (#1882).
 *
 * A relative address is resolved against the list's own: a path beside a list on disk, with the
 * backslashes of a list written on Windows read as separators, and an address beside a list on a
 * server. A `file://` address becomes the path it names.
 *
 * A list from a web server names only what the web can: an entry, a picture or a guide at a file of the device, or
 * at an address such as `smb:`, is left out. A list on the device can name anything. Text with more
 * than 300,000 entries is no list, and its answer is null.
 *
 * The text is read as it is given; see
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
     * as `group-title`, and each `#KODIPROP` line under its own name. An XSPF track's `<annotation>` is there
     * as `annotation`.
     *
     * The picture that a list names for an item is also the [MediaItem.cover] of the item here, with
     * [CoverSource.preferFile], so it shows until the file's own is read. [parse] leaves it out.
     */
    public fun entries(text: String, base: String): List<PlaylistEntry>? =
        io.github.yuroyami.kiteplayer.internal.PlaylistText.contents(text, base)?.entries

    /** [entries], with what the list says about itself (#1881). */
    public fun contents(text: String, base: String): PlaylistContents? =
        io.github.yuroyami.kiteplayer.internal.PlaylistText.contents(text, base)

    /**
     * Where [entry], an address a playlist at [base] names, points: an address beside a list on a
     * server resolved as RFC 3986 says, and a path beside a list on disk, as [parse] resolves every
     * entry. An address with a scheme of its own stands, except a `file://` one, which becomes the
     * path it names. For a caller that reads a playlist [parse] does not, such as an HLS master
     * playlist whose backup variants it wants to open (#440).
     */
    public fun resolve(base: String, entry: String): String =
        io.github.yuroyami.kiteplayer.internal.playlistAddress(base, entry)

    /**
     * The text of a playlist file with [contents], for the app to save as UTF-8 (#1684). [entries] and the other
     * readers here give the same items back from it, and other players open it.
     *
     * [base] is the address that the list will have. An address in its folder, or in a folder that both share, is
     * then written relative to it, so the list can move together with its files. A file
     * name with `%`, `#` or `?` keeps its whole address in M3U8 and PLS, because players read these two ways. Null writes each address as it is.
     *
     * Request headers, a name and password in an address, and the license lines of protected streams are left out,
     * also where [PlaylistEntry.attributes] hold them. [withSecrets] writes them where the format has a place, which is M3U8 for all but the addresses. A token in
     * the query of an address is part of the address and stays.
     *
     * What each format holds is said at [PlaylistFormat]. Anything else of an item, such as its subtitle files or
     * its own reader, is not written.
     */
    @kotlin.jvm.JvmOverloads
    public fun write(
        contents: PlaylistContents,
        format: PlaylistFormat = PlaylistFormat.M3u8,
        base: String? = null,
        withSecrets: Boolean = false,
    ): String = io.github.yuroyami.kiteplayer.internal.PlaylistWriter(base, withSecrets).write(contents, format)

    /** [write] for plain items, such as [PlayerSnapshot.queue]. The picture of an item is its [MediaItem.cover]. */
    @kotlin.jvm.JvmOverloads
    public fun write(
        items: List<MediaItem>,
        format: PlaylistFormat = PlaylistFormat.M3u8,
        base: String? = null,
        withSecrets: Boolean = false,
    ): String = write(
        PlaylistContents(items.map { PlaylistEntry(it, length = it.clip?.length, artwork = it.cover?.uri) }),
        format,
        base,
        withSecrets,
    )
}

/** The kind of file that [Playlists.write] makes. */
public enum class PlaylistFormat {
    /**
     * M3U in UTF-8, which nearly every player reads. It holds all that [PlaylistContents] has but the author: titles, artists,
     * albums, lengths, pictures, the attributes of a TV list, and the part of a file that an item plays.
     */
    M3u8,

    /** XSPF, an XML list. It holds titles, artists, albums, lengths, pictures, and the author of the list. */
    Xspf,

    /** PLS, the list of older radio stations. It holds addresses, titles and lengths. */
    Pls,
}

/** One item of a playlist, and what the list says about it. See [Playlists.entries]. */
public class PlaylistEntry(
    public val item: MediaItem,
    /** The attributes by their names in lower case, or an empty map for a list that gives none. */
    public val attributes: Map<String, String> = emptyMap(),
    /**
     * How long the item is, as the list states it (#1881), or null when it does not say, which a length of zero or
     * less means too. The file itself can be longer or shorter.
     */
    public val length: Duration? = null,
    /** The address of the picture that the list names for the item, resolved as the item's own is, or null. */
    public val artwork: String? = null,
) {
    /** [length] in milliseconds, or -1 when the list does not say. For Java, which cannot read a [Duration] (#1241). */
    public val lengthMillis: Long get() = length?.inWholeMilliseconds ?: -1L

    override fun equals(other: Any?): Boolean =
        this === other || other is PlaylistEntry && item == other.item && attributes == other.attributes &&
            length == other.length && artwork == other.artwork

    override fun hashCode(): Int = 31 * (31 * (31 * item.hashCode() + attributes.hashCode()) + length.hashCode()) + artwork.hashCode()

    override fun toString(): String =
        "PlaylistEntry(item=$item, attributes=$attributes, length=$length, artwork=${artwork?.let(::redactUri)})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        item: MediaItem = this.item,
        attributes: Map<String, String> = this.attributes,
        length: Duration? = this.length,
        artwork: String? = this.artwork,
    ): PlaylistEntry = PlaylistEntry(item, attributes, length, artwork)
}

/**
 * A whole playlist: its entries, and what it says about itself (#1881). See [Playlists.contents] and
 * [KitePlayer.readPlaylistContents].
 *
 * @property entries what the list names, in its order.
 * @property title the list's own title: `#PLAYLIST` in M3U, `<title>` in XSPF, and the album of a cue sheet.
 * @property author who made it: `<creator>` in XSPF, and the performer of a cue sheet.
 * @property artwork the address of its picture: `<image>` in XSPF, and an `#EXTIMG` before the first item in M3U.
 * @property guides the addresses of the TV guides that an IPTV list names in its first line, as `url-tvg` or
 *   `x-tvg-url`. The player reads none of them.
 */
public class PlaylistContents(
    public val entries: List<PlaylistEntry>,
    public val title: String? = null,
    public val author: String? = null,
    public val artwork: String? = null,
    public val guides: List<String> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlaylistContents && entries == other.entries && title == other.title &&
            author == other.author && artwork == other.artwork && guides == other.guides

    override fun hashCode(): Int {
        var result = entries.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + author.hashCode()
        result = 31 * result + artwork.hashCode()
        result = 31 * result + guides.hashCode()
        return result
    }

    override fun toString(): String =
        "PlaylistContents(entries=$entries, title=$title, author=$author, artwork=${artwork?.let(::redactUri)}, " +
            "guides=${guides.map(::redactUri)})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        entries: List<PlaylistEntry> = this.entries,
        title: String? = this.title,
        author: String? = this.author,
        artwork: String? = this.artwork,
        guides: List<String> = this.guides,
    ): PlaylistContents = PlaylistContents(entries, title, author, artwork, guides)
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
