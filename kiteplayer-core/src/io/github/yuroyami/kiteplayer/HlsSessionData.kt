package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri

/**
 * One fact that an HLS stream carries for the app, from an `EXT-X-SESSION-DATA` tag of its main playlist (#1590): a
 * title, a rating, or anything else that the service and its app agree on. [PlayerSnapshot.sessionData] lists them.
 *
 * It has a [value], or a [uri] whose content [KitePlayer.loadSessionData] reads.
 */
public class HlsSessionData(
    /** What the entry is, by a name of the service such as `com.example.title`. Entries in several languages share it. */
    public val id: String,
    /** The text of the entry, or null when it is at [uri]. */
    public val value: String? = null,
    /** The language of [value] as a tag such as `fr`, or null when not stated. */
    public val language: String? = null,
    /** The whole address of the entry's content, or null. The player reads it only when it is asked to. */
    public val uri: String? = null,
    /** What the content at [uri] is, `JSON` or `RAW`, or null when not stated, which means JSON. */
    public val format: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HlsSessionData) return false
        return id == other.id && value == other.value && language == other.language && uri == other.uri && format == other.format
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + value.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + uri.hashCode()
        result = 31 * result + format.hashCode()
        return result
    }

    override fun toString(): String =
        "HlsSessionData(id=$id, value=$value, language=$language, uri=${uri?.let(::redactUri)}, format=$format)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        value: String? = this.value,
        language: String? = this.language,
        uri: String? = this.uri,
        format: String? = this.format,
    ): HlsSessionData = HlsSessionData(id = id, value = value, language = language, uri = uri, format = format)
}
