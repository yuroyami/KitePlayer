package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaContainer

/** What a file on the disk says without FFmpeg: its [size], and its first bytes, [FILE_HEAD_BYTES] at most. */
internal class LocalFileFacts(val size: Long, val head: ByteArray)

/** Enough for the program maps of a transport stream. */
internal const val FILE_HEAD_BYTES: Int = 64 * 1024

/** Reads the file at [path], or answers null when it is no plain file or cannot be read. */
internal expect fun localFileFacts(path: String): LocalFileFacts?

/** The formats of FFmpeg that name an address of a stream, where a file beside it is only a list or a description. */
internal val STREAM_FORMATS = setOf("hls", "dash", "rtsp", "sdp", "concat")

/**
 * The container of [input] by FFmpeg's name of it. FFmpeg has one name for Matroska and WebM and one for MP4 and
 * QuickTime. [head], the first bytes of the file, tells the first two apart, and the brand tells the others.
 */
internal fun containerOf(input: SourceInput, head: ByteArray?): MediaContainer {
    val name = input.formatName
    return when {
        input.isPictureFile || name.endsWith("_pipe") || name in PICTURES -> MediaContainer.Picture
        name.startsWith("matroska") -> if (head != null && isWebM(head)) MediaContainer.WebM else MediaContainer.Matroska
        name.startsWith("mov") -> movContainer(input.metadata["major_brand"])
        else -> CONTAINERS[name] ?: MediaContainer.Other
    }
}

/** An old QuickTime film has no brand at all, and every MP4 file has one. */
private fun movContainer(brand: String?): MediaContainer = when (brand?.trim()) {
    null, "", "qt" -> MediaContainer.QuickTime
    in PICTURE_BRANDS -> MediaContainer.Picture
    else -> MediaContainer.Mp4
}

/** True when the header in [head] has the document type `webm`, which element 4282 holds. */
private fun isWebM(head: ByteArray): Boolean =
    (0..minOf(head.size, WEBM_HEAD) - WEBM.size).any { at -> WEBM.indices.all { head[at + it] == WEBM[it] } }

/** Enough for the header of a Matroska file. */
private const val WEBM_HEAD = 64

private val WEBM = byteArrayOf(0x42, 0x82.toByte(), 0x84.toByte()) + "webm".encodeToByteArray()

private val PICTURES = setOf("image2", "gif", "apng", "ico", "webp", "webp_anim")

/** The still and animated pictures of AVIF and HEIF. */
private val PICTURE_BRANDS = setOf("avif", "avis", "mif1", "msf1", "heic", "heix", "hevc", "hevx", "heim", "heis")

private val CONTAINERS = mapOf(
    "mpegts" to MediaContainer.MpegTs,
    "mpegtsraw" to MediaContainer.MpegTs,
    "mpeg" to MediaContainer.MpegPs,
    "avi" to MediaContainer.Avi,
    "flv" to MediaContainer.Flv,
    "live_flv" to MediaContainer.Flv,
    "asf" to MediaContainer.Asf,
    "asf_o" to MediaContainer.Asf,
    "ogg" to MediaContainer.Ogg,
    "wav" to MediaContainer.Wav,
    "w64" to MediaContainer.Wav,
    "aiff" to MediaContainer.Aiff,
    "flac" to MediaContainer.Flac,
    "mp3" to MediaContainer.Mp3,
    "aac" to MediaContainer.Aac,
    "hls" to MediaContainer.Hls,
    "dash" to MediaContainer.Dash,
    "rtsp" to MediaContainer.Rtsp,
)
