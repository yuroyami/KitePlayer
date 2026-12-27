package io.github.yuroyami.kiteplayer

/**
 * The sound settings that start from [AudioConfig] and can change while the player runs (#1267).
 * [PlayerSnapshot.audioSettings] publishes them.
 *
 * They are what the app asked for. What the output does with them is in [PlayerSnapshot.audioOutput]
 * and [PlayerSnapshot.appliedReplayGainDb].
 */
public class AudioSettings(
    /** Which ReplayGain counts. See [KitePlayer.setReplayGain]. */
    public val replayGain: ReplayGainMode = ReplayGainMode.Off,
    /** Added to every ReplayGain, in decibels. See [AudioConfig.replayGainPreampDb]. */
    public val replayGainPreampDb: Float = 0f,
    /** The gain of an item that has none, in decibels. See [AudioConfig.replayGainFallbackDb]. */
    public val replayGainFallbackDb: Float = 0f,
    /** Whether surround folds into headphones binaurally. See [KitePlayer.setBinauralDownmix]. */
    public val binauralDownmix: Boolean = false,
    /** How the sound leaves the device. See [KitePlayer.setOutputMode]. */
    public val outputMode: AudioOutputMode = AudioOutputMode.Pcm,
    /** What may pass through to a receiver while [outputMode] is [AudioOutputMode.Passthrough]. */
    public val passthrough: PassthroughConfig = PassthroughConfig.Everything,
    /**
     * The output device the app chose, or null for the one of [PlayerConfig.backends], which is
     * normally the system default. See [KitePlayer.setAudioOutputDevice].
     */
    public val outputDeviceId: String? = null,
    /** What the sound is for. See [KitePlayer.setAudioPurpose]. */
    public val purpose: AudioPurpose = AudioPurpose.Media,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioSettings) return false
        return replayGain == other.replayGain &&
            replayGainPreampDb.compareTo(other.replayGainPreampDb) == 0 &&
            replayGainFallbackDb.compareTo(other.replayGainFallbackDb) == 0 &&
            binauralDownmix == other.binauralDownmix &&
            outputMode == other.outputMode &&
            passthrough == other.passthrough &&
            outputDeviceId == other.outputDeviceId &&
            purpose == other.purpose
    }

    override fun hashCode(): Int {
        var result = replayGain.hashCode()
        result = 31 * result + replayGainPreampDb.hashCode()
        result = 31 * result + replayGainFallbackDb.hashCode()
        result = 31 * result + binauralDownmix.hashCode()
        result = 31 * result + outputMode.hashCode()
        result = 31 * result + passthrough.hashCode()
        result = 31 * result + outputDeviceId.hashCode()
        result = 31 * result + purpose.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioSettings(replayGain=$replayGain, replayGainPreampDb=$replayGainPreampDb, " +
            "replayGainFallbackDb=$replayGainFallbackDb, binauralDownmix=$binauralDownmix, " +
            "outputMode=$outputMode, passthrough=$passthrough, outputDeviceId=$outputDeviceId, purpose=$purpose)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        replayGain: ReplayGainMode = this.replayGain,
        replayGainPreampDb: Float = this.replayGainPreampDb,
        replayGainFallbackDb: Float = this.replayGainFallbackDb,
        binauralDownmix: Boolean = this.binauralDownmix,
        outputMode: AudioOutputMode = this.outputMode,
        passthrough: PassthroughConfig = this.passthrough,
        outputDeviceId: String? = this.outputDeviceId,
        purpose: AudioPurpose = this.purpose,
    ): AudioSettings = AudioSettings(
        replayGain, replayGainPreampDb, replayGainFallbackDb, binauralDownmix, outputMode, passthrough, outputDeviceId,
        purpose,
    )
}
