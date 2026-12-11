package io.github.yuroyami.kiteplayer

/**
 * A compressed sound format that a receiver, such as an AV amplifier over HDMI, can decode itself
 * (#180). With [AudioConfig.outputMode] set to [AudioOutputMode.Passthrough], a track in one of
 * these formats goes to the output as it is, without the player decoding it.
 *
 * The player tells them apart by FFmpeg's codec name and profile number
 * ([io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo.codecProfile]).
 */
public enum class AudioEncoding {
    /** Dolby Digital, FFmpeg's `ac3`. */
    Ac3,

    /** Dolby Digital Plus, FFmpeg's `eac3`. */
    EAc3,

    /** Dolby Digital Plus with Atmos objects (joint object coding), FFmpeg's `eac3` with profile 30. */
    EAc3Joc,

    /** DTS core, FFmpeg's `dts` with no extension profile. */
    Dts,

    /** DTS-HD High Resolution or Master Audio, FFmpeg's `dts` with a profile from 50 to 62, Express apart. */
    DtsHd,

    /** Dolby TrueHD, FFmpeg's `truehd`, Atmos included. */
    DolbyTrueHd,
}

/**
 * Which compressed formats pass through to a receiver when [AudioConfig.outputMode] is
 * [AudioOutputMode.Passthrough] (#180). A track in any other format is decoded as usual.
 *
 * A plain class, not a data class, so that a field can be added later without breaking callers.
 */
public class PassthroughConfig(
    /** The formats that may pass. A track in a format not listed here is decoded. */
    public val encodings: Set<AudioEncoding> = AudioEncoding.entries.toSet(),
    /**
     * When the output refuses DTS-HD but takes DTS, send the DTS core of each frame, which every
     * DTS receiver plays. True by default. Only a core in the big-endian 16-bit form can be cut out;
     * any other DTS-HD stream is decoded.
     */
    public val dtsCoreFallback: Boolean = true,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PassthroughConfig) return false
        return encodings == other.encodings && dtsCoreFallback == other.dtsCoreFallback
    }

    override fun hashCode(): Int = 31 * encodings.hashCode() + dtsCoreFallback.hashCode()

    override fun toString(): String = "PassthroughConfig(encodings=$encodings, dtsCoreFallback=$dtsCoreFallback)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        encodings: Set<AudioEncoding> = this.encodings,
        dtsCoreFallback: Boolean = this.dtsCoreFallback,
    ): PassthroughConfig = PassthroughConfig(encodings, dtsCoreFallback)

    public companion object {
        /** Every format passes, with the DTS core fallback on. The default. */
        public val Everything: PassthroughConfig = PassthroughConfig()

        /** No format passes, so every track is decoded even in passthrough mode. */
        public val Off: PassthroughConfig = PassthroughConfig(encodings = emptySet())
    }
}
