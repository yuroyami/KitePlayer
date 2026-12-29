package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.ColorTransfer
import io.github.yuroyami.kiteffmpeg.PixelFormat
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.ObjectAudio
import io.github.yuroyami.kiteplayer.TrackDynamicRange

/** What this stream says about its range of brightness, or null when it says nothing (#1777). */
internal fun StreamInfo.trackDynamicRange(): TrackDynamicRange? {
    val video = video ?: return null
    if (video.dolbyVision != null) return TrackDynamicRange.DolbyVision
    // Without a word in the file, the curve here is KiteFFmpeg's guess by the size of the picture.
    if (!video.color.transferSpecified) return null
    return when (video.color.transfer) {
        ColorTransfer.Unspecified -> null
        ColorTransfer.SmpteSt2084 -> TrackDynamicRange.Hdr10
        ColorTransfer.AribStdB67 -> TrackDynamicRange.Hlg
        else -> TrackDynamicRange.Standard
    }
}

/** The bits of one colour in [format], by FFmpeg's name for it, or null for a name that does not tell. */
internal fun colourBits(format: PixelFormat): Int? {
    val name = format.name
    val end = name.removeSuffix("le").removeSuffix("be")
    return when {
        name.isEmpty() || name == "none" -> null
        name.startsWith("mono") -> 1
        // Without an order of bytes a colour fits in one, and the numbers count something else: nv12, yuv420p, rgb24.
        end == name -> 8
        end.startsWith("rgb48") || end.startsWith("bgr48") || end.startsWith("rgba64") || end.startsWith("bgra64") || end == "ya16" || end == "ayuv64" -> 16
        end.startsWith("rgb5") || end.startsWith("bgr5") || end.startsWith("rgb4") || end.startsWith("bgr4") -> null
        "2rgb10" in end || "2bgr10" in end || end == "nv20" || end == "xv30" || end == "v30x" -> 10
        end == "xv36" -> 12
        end == "xv48" -> 16
        // A float has 16 or 32 bits and no steps to count.
        "f16" in end || "f32" in end -> null
        // yuv420p10, yuva444p12, p010, y212, gbrp14, gray16, xyz12, p416.
        else -> end.takeLast(2).toIntOrNull()?.takeIf { it in 9..16 }
    }
}

/** What FFmpeg's profile number of a sound says about objects (#1777). FFmpeg names both Atmos profiles 30, and DTS:X 61 and 62. */
internal fun objectAudioOf(codec: String, profile: Int?): ObjectAudio? = when {
    (codec == "eac3" || codec == "truehd") && profile == 30 -> ObjectAudio.DolbyAtmos
    codec == "dts" && (profile == 61 || profile == 62) -> ObjectAudio.DtsX
    else -> null
}

/** Looks for HDR10+ in the first keyframes of each PQ stream, the only place where most files have it (#1777). */
internal class Hdr10PlusLook {
    private val looks = HashMap<Int, Int>()

    /** The streams it was found in. */
    var streams: Set<Int> = emptySet()
        private set

    /** Whether [packet] of [stream] is the first to show it. */
    suspend fun isIn(packet: SourcePacket, stream: StreamInfo?): Boolean {
        if (!packet.isKeyframe || packet.streamIndex in streams) return false
        val looked = looks[packet.streamIndex] ?: 0
        if (looked >= KEYFRAMES || stream?.codec?.name !in CODECS || stream?.trackDynamicRange() != TrackDynamicRange.Hdr10) return false
        looks[packet.streamIndex] = looked + 1
        if (!hasHdr10Plus(packet.payload())) return false
        streams = streams + packet.streamIndex
        return true
    }

    private companion object {
        const val KEYFRAMES = 3
        val CODECS = setOf("hevc", "av1", "vvc")
    }
}

/**
 * Whether the start of a picture in [payload] holds an HDR10+ message: an ITU-T T.35 one of the United States and Samsung,
 * application 4 (SMPTE ST 2094-40). It stands before the picture itself, in the same bytes in HEVC, VVC and AV1.
 */
internal fun hasHdr10Plus(payload: ByteArray): Boolean =
    (0..minOf(payload.size, MESSAGE_REACH) - MESSAGE.size).any { at -> MESSAGE.indices.all { payload[at + it] == MESSAGE[it] } }

private val MESSAGE = byteArrayOf(0xB5.toByte(), 0x00, 0x3C, 0x00, 0x01, 0x04)
private const val MESSAGE_REACH = 16 * 1024
