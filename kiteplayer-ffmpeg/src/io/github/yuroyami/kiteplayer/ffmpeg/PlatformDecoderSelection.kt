package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.CodecId
import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteffmpeg.HardwareAccel
import io.github.yuroyami.kiteffmpeg.HardwareSupport
import io.github.yuroyami.kiteplayer.network.hlsVideoCodecFamily
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * How a platform reaches its hardware decoder, because FFmpeg has two shapes and they open
 * differently. A [NamedDecoder] IS the hardware path under its own decoder name
 * (`h264_mediacodec`); an [Accel] is an HWACCEL attached behind the ordinary decoder before open
 * (VideoToolbox). The policy table below cares only about [kind]; the factory cares which shape
 * it must hand to KiteFFmpeg.
 */
internal sealed class HardwareRoute {
    abstract val kind: HwdecKind

    internal data class NamedDecoder(
        val decoder: DecoderId,
        override val kind: HwdecKind,
    ) : HardwareRoute()

    internal data class Accel(
        val accel: HardwareAccel,
        override val kind: HwdecKind,
        /**
         * The decoder to attach [accel] to, by name, or null for the one FFmpeg finds first for
         * the codec. Needed when that first one cannot take the attach, as dav1d cannot for AV1.
         */
        val decoder: DecoderId? = null,
    ) : HardwareRoute()
}

/**
 * The hardware routes to open, tried in order, and the recovery contract attached to that choice.
 * Every platform offers one route at most, except the desktop JVM on Linux, which offers NVDEC and
 * then VA-API (#695).
 */
internal data class DecoderSelection(
    val routes: List<HardwareRoute>,
    val mayFallback: Boolean,
    val requiresHardware: Boolean,
) {
    /** The first route, or null to decode in software. */
    val hardware: HardwareRoute? get() = routes.firstOrNull()
}

/**
 * Whether this device decodes the picture codec [codec] in hardware for a picture of [width] x [height], or null when it cannot
 * tell. [codec] is a name as a playlist or a manifest writes it, such as `hvc1.1.6.L93.B0`; without a size it asks for 720p.
 *
 * The player chooses the codec of a stream by it (#1695). Give it to a download, so what is stored plays from the chip too:
 * `DownloadSelection(decodesInHardware = ::decodesInHardware)`. It asks `MediaCodecList` on Android, VideoToolbox on Apple
 * platforms, the browser's `MediaCapabilities`, and the graphics driver on the desktop. The first question for a codec can take some
 * tenths of a second there. An answer is no promise: the player still falls back to the processor when the chip refuses.
 */
public suspend fun decodesInHardware(codec: String, width: Int?, height: Int?): Boolean? {
    val name = codec.trim()
    val decoder = ffmpegDecoderForCodec(name.lowercase())?.takeIf { hlsVideoCodecFamily(name) != null } ?: return null
    val key = "$name $width $height"
    hardwareAnswers.value[key]?.let { return it.yes }
    val answer = platformDecodesInHardware(name, decoder, width?.takeIf { it > 0 } ?: 1280, height?.takeIf { it > 0 } ?: 720)
    hardwareAnswers.update { if (it.size < MOST_ANSWERS) it + (key to HardwareAnswer(answer)) else mapOf(key to HardwareAnswer(answer)) }
    return answer
}

private class HardwareAnswer(val yes: Boolean?)

private val hardwareAnswers = atomic(emptyMap<String, HardwareAnswer>())
private const val MOST_ANSWERS = 256

/** The question of [decodesInHardware], where [codec] is the name in the stream and [decoder] the one FFmpeg uses. */
internal expect suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean?

/** The answer of the driver behind each route that this platform offers for [decoder]: yes when one takes it, no when none does. */
internal fun routeDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? {
    val accels = platformDecoderSelection(decoder, HwdecPolicy.Auto).routes.filterIsInstance<HardwareRoute.Accel>()
    val answers = accels.map { route ->
        // VideoToolbox answers for a codec only, and a chip that takes HEVC takes its ten bits too, but for a few of 2015.
        val profile = if (route.accel == HardwareAccel.VideoToolbox) null else profileOf(codec)
        val answer = runCatching { FFmpeg.hardwareDecodeSupport(CodecId(decoder), route.accel, width, height, profile) }.getOrDefault(HardwareSupport.Unknown)
        if (answer == HardwareSupport.Yes) return true
        answer
    }
    return if (HardwareSupport.Unknown in answers) null else false
}

/** The profile that [codec] names, as FFmpeg writes it, or null for the usual one with 8 bits. */
private fun profileOf(codec: String): String? {
    val parts = codec.lowercase().split('.')
    return when (hlsVideoCodecFamily(codec)) {
        "hevc" -> if (parts.getOrNull(1)?.trimStart('a', 'b', 'c') == "2") "Main 10" else null
        "vp09" -> if (parts.getOrNull(1)?.toIntOrNull() == 2) "Profile 2" else null
        else -> null
    }
}

/** Resolves [policy] against the hardware routes the current platform can actually open. */
internal expect fun platformDecoderSelection(codec: String, policy: HwdecPolicy): DecoderSelection

/**
 * The platform's own audio decoder for [codec], by FFmpeg decoder name, or null to decode in software.
 *
 * Audio gets a name and no [HardwareRoute], because the two shapes FFmpeg offers for video do not
 * both exist here: AudioToolbox is a NAMED decoder (`aac_at`) and never an hwaccel. There is also no
 * [HwdecPolicy] argument. `HwdecPolicy` describes what the VIDEO path may do, its `Require` means
 * "refuse rather than decode this picture in software", and applying that to audio would refuse every
 * file whose codec has no platform twin. Audio's contract is softer by nature: prefer the platform
 * decoder, fall back silently-but-warned at open, never refuse.
 *
 * [codec] is FFmpeg's decoder short name, the same string the video table matches on.
 */
internal expect fun platformAudioDecoder(codec: String): DecoderId?

/**
 * The policy table shared by the platform actuals and its exhaustive common test.
 *
 * [routes] is empty when the codec is ineligible on this platform. A required but ineligible
 * request stays distinguishable from an ordinary software choice through
 * [DecoderSelection.requiresHardware]. `Prefer` keeps only the kinds in its order, in its order.
 */
internal fun decoderSelection(
    policy: HwdecPolicy,
    routes: List<HardwareRoute>,
): DecoderSelection {
    val chosen = when (policy) {
        HwdecPolicy.Off -> emptyList()
        HwdecPolicy.Auto, HwdecPolicy.Require -> routes
        is HwdecPolicy.Prefer -> policy.order.mapNotNull { kind -> routes.firstOrNull { it.kind == kind } }.distinct()
    }
    val required = policy == HwdecPolicy.Require
    return DecoderSelection(chosen, mayFallback = !required && chosen.isNotEmpty(), requiresHardware = required)
}

/** [decoderSelection] for a platform that offers one [route] at most. */
internal fun decoderSelection(policy: HwdecPolicy, route: HardwareRoute?): DecoderSelection =
    decoderSelection(policy, listOfNotNull(route))

/**
 * The codecs VideoToolbox decodes, for the Apple native targets and for the desktop JVM on macOS.
 * Both link an FFmpeg that carries the same VideoToolbox hwaccels.
 *
 * AV1 sits with h264 and hevc because the hwaccel is REAL in the build, not because the codec is
 * fashionable: `ff_av1_videotoolbox_hwaccel` is a defined symbol in the shipped `libavcodec.a`, so
 * FFmpeg's `av1` decoder can attach it. Leaving av1 out of this list meant the route was never asked
 * for, so the decoder opened with no hwaccel at all, and `av1dec.c` is a hwaccel shell that answers
 * ENOSYS (-78) in that state.
 *
 * The AV1 route names that decoder, because it is not the one FFmpeg finds first. The build also
 * carries dav1d, which comes first for the codec and cannot take the attach, so an attach by codec
 * decoded in software while the status said VideoToolbox (#95). A device with no AV1 silicon
 * (anything before A17 Pro / M3) refuses the attach at the first packet, and the measured fallback
 * then decodes with dav1d.
 *
 * The measured runs behind this comment were on an M2, which has no AV1 silicon, so they prove the
 * refusal-and-fallback path and NOT that the attach succeeds. A named simulator carries a phone's
 * name and its host's hardware; the two must never be read as one. Positive proof needs an
 * A17 Pro / M3 or newer machine and is still owed.
 *
 * vp9 routes only when [vp9] is true (#643). VideoToolbox decodes VP9 through a supplemental
 * decoder that macOS 11 and later registers on request, and KiteFFmpeg builds the VP9 hwaccel for
 * macOS only. The caller passes the answer of VideoToolbox itself after that registration. A
 * MacBook Air M2 answers true. prores and the mpeg-family hwaccels are the same shape as AV1 and
 * are eligible in principle, but no fixture exercises them yet, and this project does not
 * advertise a route it has never measured.
 */
internal fun String.videoToolboxRoute(vp9: Boolean = false): HardwareRoute? = when (trim().lowercase()) {
    "h264", "avc1", "hevc", "h265", "hev1" ->
        HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox)
    "av1" -> HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox, decoder = DecoderId("av1"))
    "vp9", "vp09" -> if (vp9) HardwareRoute.Accel(HardwareAccel.VideoToolbox, HwdecKind.VideoToolbox) else null
    else -> null
}

/**
 * The codecs Direct3D 11 decodes, for the native Windows target and for the desktop JVM on Windows
 * (#101). KiteFFmpeg's Windows builds attach a Direct3D 11 device behind exactly these ordinary
 * decoders and no others, so the table names no codec the library cannot attach. Whether this
 * machine's GPU decodes the stream is FFmpeg's runtime answer: a machine with no usable device
 * refuses at open, a stream the GPU cannot take comes back as software frames, and the measured
 * fallback handles both, as it does for VideoToolbox.
 *
 * The AV1 route names FFmpeg's own `av1` decoder, as the VideoToolbox one does (#643). KiteFFmpeg
 * 0.7.0 builds the D3D11VA AV1 hwaccel, and FFmpeg finds dav1d first for that codec, which cannot
 * take the attach. No Windows machine with AV1 decode has run this route yet.
 */
internal fun String.d3d11vaRoute(): HardwareRoute? = when (trim().lowercase()) {
    "h264", "avc1", "hevc", "h265", "hev1", "vp9", "mpeg2video", "vc1", "wmv3" ->
        HardwareRoute.Accel(HardwareAccel.D3d11va, HwdecKind.D3d11va)
    "av1" -> HardwareRoute.Accel(HardwareAccel.D3d11va, HwdecKind.D3d11va, decoder = DecoderId("av1"))
    else -> null
}

/**
 * The options of a decoder on the route [accel], from the backend's own [given] ones, which win.
 *
 * FFmpeg gives a Direct3D 11 decoder a fixed number of surfaces at its open, and each frame the
 * player holds keeps one: the queue of four and the one or two a renderer draws. MPEG-2 has six in
 * all and AV1 twelve, so they ran out, and the rest of the item decoded on the CPU (#1219). The six
 * asked for here cover the default [io.github.yuroyami.kiteplayer.BufferPolicy.videoFrameQueue].
 */
internal fun routeDecoderOptions(given: Map<String, String>, accel: HardwareAccel?): Map<String, String> =
    if (accel == HardwareAccel.D3d11va && EXTRA_HW_FRAMES !in given) given + (EXTRA_HW_FRAMES to "6") else given

private const val EXTRA_HW_FRAMES = "extra_hw_frames"
