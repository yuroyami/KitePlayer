package io.github.yuroyami.kiteplayer.output

/**
 * One format the system's mixer lists for a USB output (#432): Android 14's `AudioMixerAttributes`,
 * reduced to what the decision reads. [handle] is the platform object, passed back unchanged when
 * the sink asks for it; tests leave it null.
 */
internal data class MixerFormat(
    val sampleRate: Int,
    val channels: Int,
    val encoding: DriverEncoding,
    /** True for `MIXER_BEHAVIOR_BIT_PERFECT`, false for the default mixer. */
    val bitPerfect: Boolean,
    val handle: Any? = null,
)

/** A USB output and the mixer formats Android lists for it (#432). */
internal class UsbRoute(
    val name: String,
    val formats: List<MixerFormat>,
    val handle: Any? = null,
    /** Whether media plays on it now, or null where Android does not say, before version 13 (#1200). */
    val playsMedia: Boolean? = null,
)

/**
 * The USB output to set the mixer of: the one media plays on (#1200). A microphone or a dock can
 * have a USB output too. Where Android does not say, the first one, and null when it says none.
 */
internal fun usbRouteForMedia(routes: List<UsbRoute>): UsbRoute? =
    routes.firstOrNull { it.playsMedia == true } ?: routes.firstOrNull { it.playsMedia == null }

/** What the sink does when bit-perfect output is asked for (#432). */
internal sealed interface BitPerfectPlan {
    /** Ask the system for [format] and open the track in it. */
    data class Open(val format: MixerFormat) : BitPerfectPlan

    /** Play PCM as usual, and say [reason] in the warning. */
    data class Refused(val reason: String) : BitPerfectPlan
}

/**
 * Whether a source of [sampleRate] Hz and [channels] channels plays bit-perfect on [route] (#432).
 *
 * It needs Android 14 ([sdk] 34) or later, a USB output, and a bit-perfect mixer format at the
 * source's own rate and channel count in an integer encoding. Of those, the deepest wins: 32-bit,
 * then packed 24-bit, then 16-bit, so a 24-bit file never loses its low bits.
 */
internal fun planBitPerfect(sdk: Int, route: UsbRoute?, sampleRate: Int, channels: Int): BitPerfectPlan {
    if (sdk < BIT_PERFECT_SDK) {
        return BitPerfectPlan.Refused("Android 13 and older cannot ask for bit-perfect output; this device runs API $sdk")
    }
    if (route == null) return BitPerfectPlan.Refused("no USB audio device is connected")
    val listed = route.formats.filter { it.bitPerfect && it.encoding.integerDepth > 0 }
    val chosen = listed
        .filter { it.sampleRate == sampleRate && it.channels == channels }
        .maxByOrNull { it.encoding.integerDepth }
    if (chosen != null) return BitPerfectPlan.Open(chosen)
    val offered = listed.map { "${it.sampleRate} Hz ${it.channels}ch ${it.encoding.integerDepth}-bit" }.distinct()
    return BitPerfectPlan.Refused(
        "the USB device ${route.name} lists no bit-perfect integer format at $sampleRate Hz with $channels channels; " +
            if (offered.isEmpty()) "it lists none" else "it lists ${offered.joinToString()}",
    )
}

/** Android 14, the first with `AudioManager.setPreferredMixerAttributes`. */
internal const val BIT_PERFECT_SDK: Int = 34

/** The bits a sample of this encoding carries as an integer, or 0 for float. */
internal val DriverEncoding.integerDepth: Int
    get() = when (this) {
        DriverEncoding.Float -> 0
        DriverEncoding.Pcm16, DriverEncoding.Pcm16Exact -> 16
        DriverEncoding.Pcm24Packed -> 24
        DriverEncoding.Pcm32 -> 32
    }

/*
 * The exact conversions (#432). The decoder hands the engine floats made from its integers by
 * dividing by 2^(bits - 1), as FFmpeg's converter does, so multiplying back gives the integer it
 * started from with no rounding: a float carries 24 significant bits, which holds every 16-bit and
 * 24-bit sample. No dither, because dither is noise added to the samples. A value at or past full
 * scale clips to the largest integer instead of wrapping.
 */

/** [count] floats of [source] from [offset] to 16-bit integers, unchanged. */
internal fun floatsToPcm16Exact(source: FloatArray, offset: Int, count: Int, destination: ShortArray) {
    for (i in 0 until count) {
        destination[i] = exactInteger(source[offset + i], 32768.0).toInt().toShort()
    }
}

/** [count] floats of [source] from [offset] to packed little-endian 24-bit integers, unchanged. */
internal fun floatsToPcm24Packed(source: FloatArray, offset: Int, count: Int, destination: ByteArray, destinationOffset: Int) {
    for (i in 0 until count) {
        val v = exactInteger(source[offset + i], 8388608.0).toInt()
        val at = destinationOffset + 3 * i
        destination[at] = v.toByte()
        destination[at + 1] = (v shr 8).toByte()
        destination[at + 2] = (v shr 16).toByte()
    }
}

/** [count] floats of [source] from [offset] to 32-bit integers, unchanged. */
internal fun floatsToPcm32(source: FloatArray, offset: Int, count: Int, destination: IntArray) {
    for (i in 0 until count) {
        destination[i] = exactInteger(source[offset + i], 2147483648.0).toInt()
    }
}

/** [sample] times [scale], rounded, and held between -[scale] and [scale] - 1. */
private fun exactInteger(sample: Float, scale: Double): Long {
    val scaled = Math.round(sample.toDouble() * scale)
    val top = scale.toLong()
    return scaled.coerceIn(-top, top - 1)
}
