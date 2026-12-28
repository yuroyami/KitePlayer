package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteffmpeg.DecoderId
import io.github.yuroyami.kiteffmpeg.HardwareAccel

/**
 * On macOS the desktop JVM attaches VideoToolbox for the same codecs as the Apple native targets,
 * because KiteFFmpeg's macOS library carries the same hwaccels. VP9 is the exception: the JVM
 * cannot ask VideoToolbox whether this Mac decodes VP9, so it stays in software (#643). On Windows
 * it attaches Direct3D 11 (#101), which KiteFFmpeg's Windows library carries.
 *
 * On Linux it tries NVDEC first and VA-API second, then software (#695), the order KiteFFmpeg
 * itself uses. Its Linux libraries carry both, and they load their drivers at run time, so a
 * machine without a driver refuses at open and plays in software with a warning.
 *
 * The software renderers read each frame of every route through its downloaded copy.
 */
internal actual fun platformDecoderSelection(codec: String, policy: HwdecPolicy): DecoderSelection =
    decoderSelection(policy, routes = desktopJvmRoutes(codec, desktopOsName))

/** The hardware routes the desktop JVM offers for [codec] on the operating system named [osName], in order. */
internal fun desktopJvmRoutes(codec: String, osName: String): List<HardwareRoute> = when {
    osName.startsWith("Mac") -> listOfNotNull(codec.videoToolboxRoute())
    osName.startsWith("Windows") -> listOfNotNull(codec.d3d11vaRoute())
    osName.startsWith("Linux") -> codec.linuxRoutes()
    else -> emptyList()
}

/**
 * The codecs the desktop JVM on Linux asks NVDEC and then VA-API for (#695). KiteFFmpeg's Linux
 * libraries carry both hwaccels for each of these codecs. The table is the Direct3D 11 one plus
 * vp8. Codecs that only one of the two carries, such as h263 and vvc on VA-API, decode in software.
 *
 * The AV1 routes name FFmpeg's own `av1` decoder, as the other desktop routes do, because FFmpeg
 * finds dav1d first for that codec and dav1d cannot take the attach.
 *
 * No Linux machine with a GPU has run either route yet. CI proves only the refusal and the
 * software fallback.
 */
internal fun String.linuxRoutes(): List<HardwareRoute> {
    val decoder = when (trim().lowercase()) {
        "h264", "avc1", "hevc", "h265", "hev1", "vp8", "vp9", "mpeg2video", "vc1", "wmv3" -> null
        "av1" -> DecoderId("av1")
        else -> return emptyList()
    }
    return listOf(
        HardwareRoute.Accel(HardwareAccel.Cuda, HwdecKind.Nvdec, decoder),
        HardwareRoute.Accel(HardwareAccel.Vaapi, HwdecKind.Vaapi, decoder),
    )
}

/**
 * Audio decodes in software on the desktop JVM. The macOS library carries AudioToolbox decoders
 * too, but nothing has measured them on the JVM, and this project offers no route it has not measured.
 */
internal actual fun platformAudioDecoder(codec: String): DecoderId? = null

/**
 * The operating system whose routes [platformDecoderSelection] offers. A test sets it to drive the
 * Linux routes on another system, where both refuse at open.
 */
@Volatile
internal var desktopOsName: String = System.getProperty("os.name").orEmpty()

/** The graphics driver answers, through the routes of [platformDecoderSelection] (#1695). */
internal actual suspend fun platformDecodesInHardware(codec: String, decoder: String, width: Int, height: Int): Boolean? =
    routeDecodesInHardware(codec, decoder, width, height)
