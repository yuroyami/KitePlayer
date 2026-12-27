package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.hlsVideoCodecFamily

/*
 * Recognising an HLS playlist, and naming the FFmpeg decoder of a codec a variant lists. RFC 8216
 * is the HLS specification. The playlists themselves are read in kiteplayer-adaptive (#1006).
 */

/** The media type that RFC 8216 gives an HLS playlist. */
internal const val HLS_MEDIA_TYPE: String = "application/vnd.apple.mpegurl"

/** RFC 8216, section 4, names the first two. FFmpeg accepts the other two, and servers send them. */
private val HLS_MEDIA_TYPES = setOf(HLS_MEDIA_TYPE, "audio/mpegurl", "application/x-mpegurl", "audio/x-mpegurl")

/**
 * True when the bytes are an HLS playlist by what is known before reading them: a [formatHint] of
 * `hls`, an HLS [contentType], or an [address] whose path ends in `.m3u8` or `.m3u`. Any other
 * format hint says the bytes are something else.
 */
internal fun looksLikeHls(formatHint: String?, contentType: String?, address: String?): Boolean {
    if (formatHint != null) return formatHint == "hls" || formatHint == "applehttp"
    val type = contentType?.substringBefore(';')?.trim()?.lowercase()
    if (type != null && type in HLS_MEDIA_TYPES) return true
    val path = address?.substringBefore('#')?.substringBefore('?')?.lowercase() ?: return false
    return path.endsWith(".m3u8") || path.endsWith(".m3u")
}

/** The most bytes read from the start of a reader to recognise a playlist by [startsLikeHls]. */
internal const val HLS_SNIFF_BYTES: Int = 64

/**
 * True when the first [length] bytes of [head] start an HLS playlist: the `#EXTM3U` tag, which RFC
 * 8216, section 4.3.1.1, puts on the first line, after an optional UTF-8 byte order mark and
 * whitespace. This is what recognises a playlist that nothing else marks, behind an address with
 * no extension that a server sends as plain text or as bytes.
 */
internal fun startsLikeHls(head: ByteArray, length: Int = head.size): Boolean {
    var at = 0
    if (length >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) at = 3
    while (at < length && head[at].toInt().toChar() in " \t\r\n") at++
    if (length - at < HLS_TAG.size) return false
    for (i in HLS_TAG.indices) if (head[at + i] != HLS_TAG[i]) return false
    return true
}

private val HLS_TAG = "#EXTM3U".encodeToByteArray()

/**
 * True when nothing about [contentType] rules out a playlist, so the bytes are worth a look: no
 * type, or one that is not audio, video, an image or a camera's row of pictures. A server that sends an HLS playlist sends it
 * as one of the HLS types, as text, or as bytes.
 */
internal fun mayBeAPlaylist(contentType: String?): Boolean {
    val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return true
    return !(type.startsWith("video/") || type.startsWith("audio/") || type.startsWith("image/") || type.startsWith("multipart/"))
}

/**
 * The FFmpeg decoder for the RFC 6381 codec [name] that a variant's `CODECS` lists, such as `h264`
 * for `avc1.640028` and `eac3` for `ec-3`, or null for a name this does not know, which a choice
 * then takes as playable rather than refuse what it cannot judge (#625).
 */
internal fun ffmpegDecoderForCodec(name: String): String? {
    val codec = name.trim().lowercase()
    when (hlsVideoCodecFamily(codec)) {
        "avc" -> return "h264"
        "hevc" -> return "hevc"
        "vvc1" -> return "vvc"
        "av01" -> return "av1"
        "vp09" -> return "vp9"
        "vp08" -> return "vp8"
        "mp4v" -> return "mpeg4"
    }
    return when (codec.substringBefore('.')) {
        "mp4a" -> when (codec.substringAfter('.', "")) {
            "40.34", "69", "6b" -> "mp3"
            "a5" -> "ac3"
            "a6" -> "eac3"
            "a9", "ac" -> "dca"
            else -> "aac"
        }
        "ac-3" -> "ac3"
        "ec-3" -> "eac3"
        "ac-4" -> "ac4"
        "opus" -> "opus"
        "flac", "fla" -> "flac"
        "alac" -> "alac"
        "vorbis" -> "vorbis"
        "mp3" -> "mp3"
        "dtsc", "dtsh", "dtsl", "dtse" -> "dca"
        else -> null
    }
}

/**
 * True when this build of KitePlayer decodes the codec [name], written as a playlist or a manifest
 * writes it, such as `hvc1.1.6.L93.B0`, or cannot tell. The player chooses its own HLS variant by
 * it. Give it to a download, so what is stored plays on this device:
 * `DownloadSelection(playsCodec = ::playsCodec)` (#1123).
 */
public fun playsCodec(name: String): Boolean = hlsCodecDecodable(name.trim().lowercase())

/** True when this build of FFmpeg decodes the codec [name] that a variant lists, or cannot tell. */
internal fun hlsCodecDecodable(name: String): Boolean {
    val decoder = ffmpegDecoderForCodec(name) ?: return true
    return runCatching { io.github.yuroyami.kiteffmpeg.FFmpeg.hasDecoder(decoder) }.getOrDefault(true)
}
