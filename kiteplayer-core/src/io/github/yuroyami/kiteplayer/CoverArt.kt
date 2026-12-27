package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri

/**
 * An item's cover picture: the album art its file carries, as an MP3, an M4A or a FLAC does (#425), or
 * the picture the app gave in [MediaItem.cover]. It is still encoded, so the one picture serves a lock screen, a notification and an application's
 * own view at whatever size each draws it.
 */
public class CoverArt(
    /** The encoded picture, a JPEG or a PNG as a rule. */
    public val bytes: ByteArray,
    /** The picture's media type, such as `image/jpeg`, or null when nothing says it. */
    public val mimeType: String?,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is CoverArt && mimeType == other.mimeType && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + (mimeType?.hashCode() ?: 0)

    override fun toString(): String = "CoverArt(${bytes.size} bytes, $mimeType)"
}

/**
 * Where the app's own picture for an item is (#1681). See [MediaItem.cover].
 *
 * ```kotlin
 * MediaItem(station, cover = CoverSource("https://example.com/station.png"))
 * MediaItem(episode, cover = CoverSource.ofBytes { database.cover(episode) })
 * ```
 *
 * The picture loads once the item is open, so a slow server holds nothing up, and the file's own
 * picture stands until it is there. An address loads through the reader of the item first, when
 * [MediaItem.io] gives one that opens other addresses, and then as an external subtitle does: with
 * the item's headers when the picture is on the item's own server. A picture that cannot be read
 * leaves the one that shows, and warns [PlaybackWarning.CoverUnreadable]. So does anything that is not
 * a JPEG, PNG, GIF, WebP, BMP, TIFF, HEIF or AVIF picture, and one of more than 16 MB.
 */
public class CoverSource(
    /** Where the picture is: a file path, or an address. A name for the log when [io] gives the bytes. */
    public val uri: String,
    /** Reads the bytes through your own code, as [SubtitleSource.io] does. A factory: each load asks for a fresh reader. */
    public val io: MediaIoFactory? = null,
    /**
     * Which picture shows when the file carries one too. False, the default, shows this one. True shows
     * the file's own, and this one only for a file with none.
     */
    public val preferFile: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CoverSource) return false
        return uri == other.uri &&
            io == other.io &&
            preferFile == other.preferFile
    }

    override fun hashCode(): Int {
        var result = uri.hashCode()
        result = 31 * result + io.hashCode()
        result = 31 * result + preferFile.hashCode()
        return result
    }

    override fun toString(): String =
        "CoverSource(uri=${redactUri(uri)}, io=$io, preferFile=$preferFile)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uri: String = this.uri,
        io: MediaIoFactory? = this.io,
        preferFile: Boolean = this.preferFile,
    ): CoverSource = CoverSource(
        uri = uri,
        io = io,
        preferFile = preferFile,
    )

    public companion object {
        /** A picture whose encoded bytes [read] gives, called for each load. It may suspend and it may throw. */
        public fun ofBytes(read: suspend () -> ByteArray): CoverSource =
            CoverSource("cover", io = { MediaIo.ofBytes(read()).open() })

        /** The picture encoded in [bytes]. Keep the array unchanged while the item is in use. */
        @kotlin.jvm.JvmStatic
        public fun ofBytes(bytes: ByteArray): CoverSource = CoverSource("cover", io = MediaIo.ofBytes(bytes))
    }
}

/** The media type of an encoded picture by its first bytes, or null for bytes that are no picture. */
internal fun pictureTypeOf(bytes: ByteArray): String? {
    fun has(at: Int, text: String) = bytes.size >= at + text.length && text.indices.all { bytes[at + it].toInt() and 0xFF == text[it].code }
    return when {
        has(0, "\u00FF\u00D8\u00FF") -> "image/jpeg"
        has(0, "\u0089PNG\r\n\u001A\n") -> "image/png"
        has(0, "GIF8") -> "image/gif"
        has(0, "RIFF") && has(8, "WEBP") -> "image/webp"
        has(0, "II*\u0000") || has(0, "MM\u0000*") -> "image/tiff"
        has(4, "ftypavif") || has(4, "ftypavis") -> "image/avif"
        has(4, "ftyphei") || has(4, "ftyphev") || has(4, "ftypmif1") || has(4, "ftypmsf1") -> "image/heic"
        has(0, "BM") && bytes.size > 26 -> "image/bmp"
        else -> null
    }
}
