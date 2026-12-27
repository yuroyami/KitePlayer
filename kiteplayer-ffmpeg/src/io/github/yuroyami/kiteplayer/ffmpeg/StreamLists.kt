package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Playlists

/*
 * The text work of a list of stream addresses, with no FFmpeg and no network (#450): the Shoutcast
 * PLS file a radio directory hands out, and a plain M3U list of streams, as opposed to an HLS
 * playlist. FFmpeg has no reader for either, and its probe takes a PLS file for LRC lyrics. The
 * entries are the player's to read and to open (#1312).
 */

/** The media types servers send a PLS file as. */
private val PLS_MEDIA_TYPES = setOf("audio/x-scpls", "audio/scpls", "application/pls", "application/pls+xml")

/**
 * True when the bytes are a PLS file by what is known before reading them: a [formatHint] of `pls`,
 * a PLS [contentType], or an [address] whose path ends in `.pls`.
 */
internal fun looksLikePls(formatHint: String?, contentType: String?, address: String?): Boolean {
    if (formatHint != null) return formatHint == "pls"
    val type = contentType?.substringBefore(';')?.trim()?.lowercase()
    if (type != null && type in PLS_MEDIA_TYPES) return true
    val path = address?.substringBefore('#')?.substringBefore('?')?.lowercase() ?: return false
    return path.endsWith(".pls")
}

/** The media types servers send a list in markup or JSON as (#1880). */
private val MARKUP_LIST_MEDIA_TYPES = setOf(
    "video/x-ms-asf", "video/x-ms-asx", "audio/x-ms-wax", "video/x-ms-wax", "video/x-ms-wvx", "audio/x-ms-asx", "application/xspf+xml",
    "application/jspf+json", "application/vnd.ms-wpl",
)
private val MARKUP_LIST_ENDINGS = listOf(".asx", ".wax", ".wvx", ".xspf", ".jspf", ".wpl", ".zpl")

/**
 * True when the server's [contentType] or the [address] can mean a list in markup or JSON, so its first bytes
 * are worth a look. They decide: many servers send ASX under the type of the film format ASF.
 */
internal fun mayBeAMarkupList(contentType: String?, address: String?): Boolean =
    contentType?.substringBefore(';')?.trim()?.lowercase() in MARKUP_LIST_MEDIA_TYPES ||
        address?.substringBefore('#')?.substringBefore('?')?.lowercase()?.let { path -> MARKUP_LIST_ENDINGS.any(path::endsWith) } == true

/** True when the first [length] bytes of [head] start a PLS file: `[playlist]` on its first line. */
internal fun startsLikePls(head: ByteArray, length: Int = head.size): Boolean {
    var at = 0
    if (length >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) at = 3
    while (at < length && head[at].toInt().toChar() in " \t\r\n") at++
    if (length - at < PLS_TAG.length) return false
    return head.decodeToString(at, at + PLS_TAG.length).equals(PLS_TAG, ignoreCase = true)
}

private const val PLS_TAG = "[playlist]"

/**
 * [bytes] when they are a list of streams, as the player's own reader of lists takes them, or null
 * when they are an HLS playlist or no list at all, such as a page of markup (#490). [text] is
 * [bytes] read as UTF-8, which the marks of a list are in under every encoding a list has, and
 * [pls] is true when the address or the server calls the file PLS. The text decides over its label:
 * a PLS file sent as M3U is still a PLS file. A server that sends the keys of one without the
 * `[playlist]` line means a PLS file too, so that line is added.
 */
internal fun streamListIn(bytes: ByteArray, text: String, pls: Boolean, address: String): ByteArray? {
    if (startsLikePls(bytes)) return bytes
    if (!pls || startsLikeHls(bytes)) return bytes.takeIf { !Playlists.parse(text, address).isNullOrEmpty() }
    return "$PLS_TAG\n".encodeToByteArray() + bytes.withoutUtf8Mark()
}

private fun ByteArray.withoutUtf8Mark(): ByteArray =
    if (size >= 3 && this[0] == 0xEF.toByte() && this[1] == 0xBB.toByte() && this[2] == 0xBF.toByte()) copyOfRange(3, size) else this
