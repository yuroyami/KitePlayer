package io.github.yuroyami.kiteplayer

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A playback preset as data: one named intent compiled into the two places
 * configuration actually goes, the [PlayerConfig] this player reads and the decoder option
 * strings a backend passes to its decoders.
 *
 * The engine stays backend-agnostic, so [decoderOptions] are plain `av_opt_set` strings here;
 * the FFmpeg backend accepts them at construction (`KiteFFmpegMediaBackend(decoderOptions)`) and
 * applies them through its typed layer. A profile is a VALUE: [toString] prints exactly what it
 * compiles to, which is what the diagnostics dump carries (law 4).
 *
 * The decoder options and low-delay decoding reach only the backend's own decoders. A stream that
 * the backend tunes with them therefore skips a renderer's own decoder, such as the MediaCodec
 * decoder of the Android views, with a [PlaybackWarning.HardwareDecodeUnavailable] warning.
 *
 * ```
 * @OptIn(KitePlayerLowLevelApi::class) // decoderOptions is low-level API
 * fun scrubbingPlayer(): KitePlayer {
 *     val profile = PlaybackProfile.Scrubbing
 *     // KitePlayer(config) fills in the platform's output and gives the native views their
 *     // renderer for this FFmpeg backend; KitePlayer.create would give them none (#601).
 *     return KitePlayer(
 *         profile.applyTo(PlayerConfig(backends = Backends(
 *             backend = KiteFFmpegMediaBackend(decoderOptions = profile.decoderOptions),
 *         ))),
 *     )
 * }
 * ```
 */
public class PlaybackProfile internal constructor(
    public val name: String,
    /** Decoder configuration as `av_opt_set` strings, for the backend's constructor. */
    @property:KitePlayerLowLevelApi
    public val decoderOptions: Map<String, String>,
    /** True when the backend should open its decoders in low-delay shape. */
    public val lowDelayDecode: Boolean,
    private val transform: (PlayerConfig) -> PlayerConfig,
) {
    /** Returns [config] with this profile's player-side choices applied. */
    public fun applyTo(config: PlayerConfig): PlayerConfig = transform(config)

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

        /** Prefer hardware decode and relax the reporting intervals. */
        public val Battery: PlaybackProfile = PlaybackProfile(
            name = "Battery",
            decoderOptions = emptyMap(),
            lowDelayDecode = false,
            transform = { config ->
                config.copy(
                    hardwareDecode = HwdecPolicy.Auto,
                    progressInterval = 500.milliseconds,
                    statsInterval = 2.seconds,
                )
            },
        )
    }
}
