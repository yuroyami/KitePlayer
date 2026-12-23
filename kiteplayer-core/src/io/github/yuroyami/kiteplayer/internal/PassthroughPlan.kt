package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.PassthroughConfig
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat

/** What an audio path does with a track when passthrough may be asked for (#180). */
internal sealed interface PassthroughPlan {
    /**
     * Send the track's packets to the output as [format]. With [coreOnly], each DTS-HD frame is cut
     * to its DTS core first ([dtsCore]).
     */
    data class Pass(val format: EncodedAudioFormat, val coreOnly: Boolean) : PassthroughPlan

    /** Decode the track, and say [reason] in the refusal warning, or nothing when null. */
    data class Decode(val reason: String?) : PassthroughPlan
}

/**
 * The format FFmpeg's [codec] with [profile] passes as, or null when it is decoded (#180). E-AC-3
 * profile 30 is Atmos (joint object coding). DTS profiles 50 to 62 are DTS-HD High Resolution and
 * Master Audio; profile 70 is DTS Express, which receivers do not take, and every other DTS profile
 * is a core.
 */
internal fun encodingOf(codec: String, profile: Int?): AudioEncoding? = when (codec) {
    "ac3" -> AudioEncoding.Ac3
    "eac3" -> if (profile == FF_PROFILE_EAC3_DDP_ATMOS) AudioEncoding.EAc3Joc else AudioEncoding.EAc3
    "dts" -> when (profile) {
        FF_PROFILE_DTS_EXPRESS -> null
        in FF_PROFILE_DTS_HD_FIRST..FF_PROFILE_DTS_HD_LAST -> AudioEncoding.DtsHd
        else -> AudioEncoding.Dts
    }
    "truehd" -> AudioEncoding.DolbyTrueHd
    else -> null
}

/**
 * The plan for a track of FFmpeg's [codec] and [profile], decoded at [sampleRate] Hz in [channels]
 * channels, when the config asks for [mode] (#180). The engine makes it before it makes any decoder,
 * so a path holds either a plan to pass or a decoder, never both.
 *
 * Passthrough must be the mode, the format must be listed in [config], and the speed must be 1,
 * because a receiver plays at its own pace. Then [supports] is asked for the format. When the output
 * refuses, DTS-HD falls back to its DTS core when [PassthroughConfig.dtsCoreFallback] allows it, and
 * E-AC-3 with Atmos falls back to E-AC-3, whose decoders play the same bytes without the objects.
 */
internal fun planPassthrough(
    mode: AudioOutputMode,
    config: PassthroughConfig,
    speed: Double,
    codec: String,
    profile: Int?,
    sampleRate: Int,
    channels: Int,
    bitrate: Long = 0L,
    supports: (EncodedAudioFormat) -> Boolean,
): PassthroughPlan {
    if (mode != AudioOutputMode.Passthrough) return PassthroughPlan.Decode(null)
    val encoding = encodingOf(codec, profile)
        ?: return PassthroughPlan.Decode("a $codec track has no form a receiver decodes")
    if (encoding !in config.encodings) {
        return PassthroughPlan.Decode("PassthroughConfig.encodings does not list $encoding")
    }
    if (speed != 1.0) return PassthroughPlan.Decode("passthrough plays only at speed 1, and the speed is $speed")
    // A DTS core holds at most 5.1 channels at 48 kHz, whatever its extensions decode to (#1169).
    fun format(e: AudioEncoding) = if (e == AudioEncoding.Dts) {
        EncodedAudioFormat(e, dtsCoreRate(sampleRate), minOf(channels, DTS_CORE_CHANNELS), codec, bitrate)
    } else {
        EncodedAudioFormat(e, sampleRate, channels, codec, bitrate)
    }
    val asked = format(encoding)
    if (supports(asked)) return PassthroughPlan.Pass(asked, coreOnly = false)
    if (encoding == AudioEncoding.DtsHd && config.dtsCoreFallback && supports(format(AudioEncoding.Dts))) {
        return PassthroughPlan.Pass(format(AudioEncoding.Dts), coreOnly = true)
    }
    if (encoding == AudioEncoding.EAc3Joc && supports(format(AudioEncoding.EAc3))) {
        return PassthroughPlan.Pass(format(AudioEncoding.EAc3), coreOnly = false)
    }
    return PassthroughPlan.Decode("the output does not take $encoding")
}

/** The rate of the DTS core inside a track that decodes at [sampleRate]: 44.1 kHz or 48 kHz at most. */
private fun dtsCoreRate(sampleRate: Int): Int = when {
    sampleRate <= 48_000 -> sampleRate
    sampleRate % 44_100 == 0 -> 44_100
    else -> 48_000
}

private const val DTS_CORE_CHANNELS = 6

/* FFmpeg's profile numbers (libavcodec/defs.h). */
private const val FF_PROFILE_EAC3_DDP_ATMOS = 30
private const val FF_PROFILE_DTS_HD_FIRST = 50
private const val FF_PROFILE_DTS_HD_LAST = 62
private const val FF_PROFILE_DTS_EXPRESS = 70
