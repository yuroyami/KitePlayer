@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Profile goldens: each profile's compiled configuration, pinned exactly. */
class PlaybackProfileTest {

    @Test
    fun scrubbingCompilesToTheSkipPairAndLateDrops() {
        val profile = PlaybackProfile.Scrubbing
        assertEquals(
            mapOf("skip_loop_filter" to "all", "skip_frame" to "nokey"),
            profile.decoderOptions,
        )
        assertFalse(profile.lowDelayDecode)
        val config = profile.applyTo(PlayerConfig())
        assertEquals(FrameDropPolicy.LateOnly, config.frameDrop)
    }

    @Test
    fun lowLatencyShrinksTheBuffersAndOpensLowDelay() {
        val profile = PlaybackProfile.LowLatency
        assertTrue(profile.decoderOptions.isEmpty())
        assertTrue(profile.lowDelayDecode)
        val config = profile.applyTo(PlayerConfig())
        assertEquals(200.milliseconds, config.buffer.readyDuration)
        assertEquals(5, config.buffer.readyPackets)
        assertEquals(1.seconds, config.buffer.softTarget)
        assertEquals(2, config.buffer.videoFrameQueue)
        assertEquals(200.milliseconds, config.buffer.liveDelay)
    }

    @Test
    fun batteryPrefersHardwareAndRelaxesReporting() {
        val profile = PlaybackProfile.Battery
        val config = profile.applyTo(PlayerConfig())
        assertEquals(HwdecPolicy.Auto, config.hardwareDecode)
        assertEquals(500.milliseconds, config.progressInterval)
        assertEquals(2.seconds, config.statsInterval)
    }

    /** One call applies the decoder half too, over what the caller set (#1266). */
    @Test
    fun aProfileCarriesItsDecoderHalf() {
        assertEquals(DecoderTuning(lowDelayDecode = true), PlaybackProfile.LowLatency.applyTo(PlayerConfig()).decoderTuning)
        val own = PlayerConfig(decoderTuning = DecoderTuning(options = mapOf("threads" to "2", "skip_frame" to "none")))
        assertEquals(
            mapOf("threads" to "2", "skip_frame" to "nokey", "skip_loop_filter" to "all"),
            PlaybackProfile.Scrubbing.applyTo(own).decoderTuning.options,
        )
    }

    @Test
    fun batteryDropsTheCostlyDrawingAndKeepsARequiredDecoder() {
        val costly = PlayerConfig(
            hardwareDecode = HwdecPolicy.Require,
            renderQuality = RenderQuality(
                dither = true, deband = true, linearLight = true,
                animationUpscaler = AnimationUpscaler.Fast, smoothMotion = true,
            ),
        )
        val config = PlaybackProfile.Battery.applyTo(costly)
        assertEquals(HwdecPolicy.Require, config.hardwareDecode)
        assertEquals(RenderQuality(dither = true), config.renderQuality)
        assertEquals(HwdecPolicy.Auto, PlaybackProfile.Battery.applyTo(PlayerConfig(hardwareDecode = HwdecPolicy.Off)).hardwareDecode)
    }

    @Test
    fun aProfilePrintsExactlyWhatItCompilesTo() {
        assertEquals(
            "PlaybackProfile(Scrubbing, decoderOptions={skip_loop_filter=all, skip_frame=nokey}, " +
                "lowDelayDecode=false)",
            PlaybackProfile.Scrubbing.toString(),
        )
    }
}
