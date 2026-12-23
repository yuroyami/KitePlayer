package io.github.yuroyami.kiteplayer

/**
 * How a backend opens its video decoders (#1266). [PlaybackProfile.applyTo] sets it from the profile,
 * and the engine hands it to the backend at every open, in `OpenContext.decoderTuning`.
 *
 * It reaches only the backend's own decoders. A stream that is tuned therefore skips a renderer's own
 * decoder, such as the MediaCodec decoder of the Android views, with a
 * [PlaybackWarning.HardwareDecodeUnavailable] warning. A backend that cannot apply a part of it leaves
 * that part.
 */
public class DecoderTuning(
    /** Whether a decoder gives each picture as soon as it can, instead of holding some back for speed. */
    public val lowDelayDecode: Boolean = false,
    /**
     * Decoder settings as the backend's own option strings, `av_opt_set` pairs for the FFmpeg one. A
     * wrong key fails the open of the decoder.
     */
    @property:KitePlayerLowLevelApi
    public val options: Map<String, String> = emptyMap(),
) {
    /** Returns a copy of this value with the given properties replaced. */
    @OptIn(KitePlayerLowLevelApi::class)
    public fun copy(
        lowDelayDecode: Boolean = this.lowDelayDecode,
        options: Map<String, String> = this.options,
    ): DecoderTuning = DecoderTuning(lowDelayDecode = lowDelayDecode, options = options)

    @OptIn(KitePlayerLowLevelApi::class)
    override fun equals(other: Any?): Boolean =
        this === other || other is DecoderTuning && lowDelayDecode == other.lowDelayDecode && options == other.options

    @OptIn(KitePlayerLowLevelApi::class)
    override fun hashCode(): Int = 31 * lowDelayDecode.hashCode() + options.hashCode()

    @OptIn(KitePlayerLowLevelApi::class)
    override fun toString(): String = "DecoderTuning(lowDelayDecode=$lowDelayDecode, options=$options)"
}
