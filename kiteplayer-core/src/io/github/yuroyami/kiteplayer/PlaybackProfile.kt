package io.github.yuroyami.kiteplayer

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A playback preset as data: one named intent that [applyTo] writes into a [PlayerConfig], the player's
 * own settings and the [PlayerConfig.decoderTuning] that its backend opens decoders with. A profile is
 * a VALUE: [toString] prints exactly what it compiles to, which is what the diagnostics dump carries.
 *
 * The decoder half reaches only the backend's own decoders. A stream that the backend tunes with it
 * therefore skips a renderer's own decoder, such as the MediaCodec decoder of the Android views, with
 * a [PlaybackWarning.HardwareDecodeUnavailable] warning.
 *
 * ```
 * val player = KitePlayer(PlaybackProfile.LowLatency.applyTo(PlayerConfig()))
 * ```
 */
public class PlaybackProfile internal constructor(
    public val name: String,
    /** Decoder settings as `av_opt_set` strings, which [applyTo] puts into [DecoderTuning.options]. */
    @property:KitePlayerLowLevelApi
    public val decoderOptions: Map<String, String>,
    /** True when the backend should open its decoders in low-delay shape, as [DecoderTuning.lowDelayDecode]. */
    public val lowDelayDecode: Boolean,
    private val transform: (PlayerConfig) -> PlayerConfig,
) {
    /**
     * Returns [config] with the whole profile applied, the decoder half included (#1266). What [config]
     * asks of its decoders beyond the profile stays.
     */
    @OptIn(KitePlayerLowLevelApi::class)
    public fun applyTo(config: PlayerConfig): PlayerConfig = transform(config).let { applied ->
        val tuning = applied.decoderTuning
        applied.copy(
            decoderTuning = tuning.copy(
                lowDelayDecode = tuning.lowDelayDecode || lowDelayDecode,
                options = tuning.options + decoderOptions,
            ),
        )
    }

    // The library printing its own field. A profile that hid its decoder options from toString
    // would be less useful in exactly the situation someone prints one.
    @OptIn(KitePlayerLowLevelApi::class)
    override fun toString(): String =
        "PlaybackProfile($name, decoderOptions=$decoderOptions, lowDelayDecode=$lowDelayDecode)"

    public companion object {
        /**
         * Fast timeline dragging: the decoder skips the loop filter and every non-keyframe, and
         * late frames drop. The picture is only keyframes; that is the point.
         */
        public val Scrubbing: PlaybackProfile = PlaybackProfile(
            name = "Scrubbing",
            decoderOptions = mapOf(
                "skip_loop_filter" to "all",
                "skip_frame" to "nokey",
            ),
            lowDelayDecode = false,
            transform = { config -> config.copy(frameDrop = FrameDropPolicy.LateOnly) },
        )

        /**
         * Small buffers and low-delay decoding: freshness over smoothness. The player holds 200 ms
         * behind a live sender ([BufferPolicy.liveDelay]).
         */
        public val LowLatency: PlaybackProfile = PlaybackProfile(
            name = "LowLatency",
            decoderOptions = emptyMap(),
            lowDelayDecode = true,
            transform = { config ->
                config.copy(
                    buffer = config.buffer.copy(
                        readyDuration = 200.milliseconds,
                        readyPackets = 5,
                        softTarget = 1.seconds,
                        videoFrameQueue = 2,
                        liveDelay = 200.milliseconds,
                    ),
                )
            },
        )

        /**
         * Less work for the same film: hardware decoding where it was off, longer reporting intervals,
         * and none of the costly parts of [RenderQuality], which are debanding, a scaler above bilinear,
         * scaling in light, the animation upscaler and smooth motion.
         */
        public val Battery: PlaybackProfile = PlaybackProfile(
            name = "Battery",
            decoderOptions = emptyMap(),
            lowDelayDecode = false,
            transform = { config ->
                config.copy(
                    // A caller who prefers or requires hardware already has it.
                    hardwareDecode = if (config.hardwareDecode == HwdecPolicy.Off) HwdecPolicy.Auto else config.hardwareDecode,
                    renderQuality = RenderQuality(dither = config.renderQuality.dither),
                    progressInterval = 500.milliseconds,
                    statsInterval = 2.seconds,
                )
            },
        )
    }
}
