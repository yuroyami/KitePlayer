package io.github.yuroyami.kiteplayer.ffmpeg

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId

internal actual fun platformDecoderSelection(codec: String, policy: HwdecPolicy): DecoderSelection =
    decoderSelection(policy, route = codec.mediaCodecRoute())

private fun String.mediaCodecRoute(): HardwareRoute? = when (trim().lowercase()) {
    "h264", "avc1" -> HardwareRoute.NamedDecoder(DecoderId.H264MediaCodec, HwdecKind.MediaCodec)
    "hevc", "h265", "hev1" -> HardwareRoute.NamedDecoder(DecoderId.HevcMediaCodec, HwdecKind.MediaCodec)
    // KiteFFmpeg builds these three too. A live stream, which takes this route rather than the
    // view's own MediaCodec decoder, decoded them on the CPU without them (#643). A phone with no
    // such decoder falls back to dav1d or FFmpeg's own, as the route allows.
    "av1", "av01" -> HardwareRoute.NamedDecoder(DecoderId.Av1MediaCodec, HwdecKind.MediaCodec)
    "vp9", "vp09" -> HardwareRoute.NamedDecoder(DecoderId.Vp9MediaCodec, HwdecKind.MediaCodec)
    "vp8", "vp08" -> HardwareRoute.NamedDecoder(DecoderId.Vp8MediaCodec, HwdecKind.MediaCodec)
    else -> null
}

/**
 * MediaCodec has audio decoders, but FFmpeg's mediacodec wrapper is video only, so there is no
 * name to hand it. An Android audio offload would go through AudioTrack, not through this seam.
 */
internal actual fun platformAudioDecoder(codec: String): DecoderId? = null

/** The phone's list of decoders answers (#1695). */
internal actual suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? {
    val mime = when (decoder) {
        "h264" -> MediaFormat.MIMETYPE_VIDEO_AVC
        "hevc" -> MediaFormat.MIMETYPE_VIDEO_HEVC
        "av1" -> "video/av01"
        "vp9" -> MediaFormat.MIMETYPE_VIDEO_VP9
        "vp8" -> MediaFormat.MIMETYPE_VIDEO_VP8
        else -> return false
    }
    val tenBit = when (decoder) {
        "hevc" -> codec.split('.').getOrNull(1)?.trimStart('A', 'B', 'C') == "2"
        "vp9" -> codec.split('.').getOrNull(1)?.toIntOrNull() == 2
        "av1" -> codec.split('.').getOrNull(3) == "10"
        else -> false
    }
    return MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        !info.isEncoder && info.isChip && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
            runCatching {
                val can = info.getCapabilitiesForType(mime)
                can.videoCapabilities?.isSizeSupported(width, height) == true && (!tenBit || can.takesTenBits(decoder))
            }.getOrDefault(false)
    }
}

/** Before Android 10 only the name tells Google's own decoders, which run on the processor, from the chip's. */
private val MediaCodecInfo.isChip: Boolean
    get() = if (Build.VERSION.SDK_INT >= 29) isHardwareAccelerated else !name.startsWith("OMX.google.") && !name.startsWith("c2.android.")

private fun MediaCodecInfo.CodecCapabilities.takesTenBits(decoder: String): Boolean {
    val wanted = when (decoder) {
        "hevc" -> setOf(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, 0x1000, 0x2000)
        "vp9" -> setOf(MediaCodecInfo.CodecProfileLevel.VP9Profile2, MediaCodecInfo.CodecProfileLevel.VP9Profile2HDR, 0x4000)
        // AV1ProfileMain10 and its HDR10 and HDR10+ forms.
        else -> setOf(0x2, 0x1000, 0x2000)
    }
    return profileLevels.any { it.profile in wanted }
}
