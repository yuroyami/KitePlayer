package io.github.yuroyami.kiteplayer

/**
 * The kind of audio output the player asks the system for (#1008). Set it with
 * [AudioConfig.outputMode], and read what the system gave in [PlayerSnapshot.audioOutput].
 */
public enum class AudioOutputMode {
    /** Decoded samples, mixed and converted by the player. Every output plays this. */
    Pcm,

    /** The compressed stream, sent as it is to a receiver that decodes it, such as an AV amplifier. */
    Passthrough,

    /** Decoded samples at the source's own rate and depth, with no mixing by the system. */
    BitPerfect,
}

/**
 * What the audio output that is open plays (#1008).
 *
 * This is what the system gave, not what [AudioConfig.outputMode] asked for. When the system
 * refuses a mode, the player plays [AudioOutputMode.Pcm], says so here, and warns once with
 * [PlaybackWarning.AudioOutputModeRefused].
 */
public class AudioOutputState(
    public val mode: AudioOutputMode,
    /** The channel count the output plays. */
    public val channels: Int,
    /** The sample rate the output plays, in Hz. */
    public val sampleRate: Int,
    /** FFmpeg's name of the codec sent to the receiver, for [AudioOutputMode.Passthrough] only. */
    public val codec: String? = null,
    /** True when the system places the sound around the listener, as spatial audio does. */
    public val spatialized: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioOutputState) return false
        return mode == other.mode &&
            channels == other.channels &&
            sampleRate == other.sampleRate &&
            codec == other.codec &&
            spatialized == other.spatialized
    }

    override fun hashCode(): Int {
        var result = mode.hashCode()
        result = 31 * result + channels
        result = 31 * result + sampleRate
        result = 31 * result + codec.hashCode()
        result = 31 * result + spatialized.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioOutputState(mode=$mode, channels=$channels, sampleRate=$sampleRate, codec=$codec, " +
            "spatialized=$spatialized)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        mode: AudioOutputMode = this.mode,
        channels: Int = this.channels,
        sampleRate: Int = this.sampleRate,
        codec: String? = this.codec,
        spatialized: Boolean = this.spatialized,
    ): AudioOutputState = AudioOutputState(mode, channels, sampleRate, codec, spatialized)
}
