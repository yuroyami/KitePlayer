@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** When the attached renderer's own decoder is asked, as Android's view has one, and what is said when it refuses. */
class RendererDecoderChoiceTest {

    private class RendererFactory(
        private val script: MediaScript,
        private val ledger: LeakLedger,
        private val refusal: String? = null,
    ) : VideoDecoderFactory {
        val asked = mutableListOf<HwdecPolicy>()
        val streams = mutableListOf<PlayerStreamInfo>()
        val speeds = mutableListOf<Double>()
        override val name: String = "the view's own"
        override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? {
            asked += hwdec
            streams += stream
            refusal?.let { throw IllegalArgumentException(it) }
            val kinds = (hwdec as? HwdecPolicy.Prefer)?.order
            if (kinds != null && HwdecKind.MediaCodec !in kinds) return null
            return object : VideoDecoder by ScriptedVideoDecoder(script, ledger, FaultPlan.None) {
                override fun setSpeed(speed: Double) {
                    speeds += speed
                }
            }
        }
    }

    private fun preferring(policy: HwdecPolicy, dumpNames: String) = runTest {
        val script = MediaScript(durationUs = 5_000_000)
        val ledger = LeakLedger()
        val factory = RendererFactory(script, ledger)
        val harness = CoreHarness(
            this,
            script = script,
            ledger = ledger,
            config = PlayerConfig(hardwareDecode = policy),
            renderer = RecordingRenderer(decoderFactories = listOf(factory)),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(listOf(policy), factory.asked)
        val line = harness.core.diagnosticsDump().lines().single { it.startsWith("videoDecoder") }
        assertTrue(dumpNames in line, line)
        assertEquals(
            emptyList(),
            harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.HardwareDecodeUnavailable>(),
        )
        harness.close()
    }

    /** `Prefer` names the kind, so the renderer's decoder of that kind is the first route (#1412). */
    @Test
    fun aPreferredKindReachesTheRenderersDecoder() =
        preferring(HwdecPolicy.Prefer(listOf(HwdecKind.MediaCodec)), dumpNames = "the view's own (the renderer's")

    /** The next decoder plays the item, so nothing warns, and the dump says why the first did not (#1409). */
    @Test
    fun theDumpSaysWhyTheRenderersDecoderWasPassedOver() = runTest {
        val script = MediaScript(durationUs = 5_000_000)
        val ledger = LeakLedger()
        val reason = "the vp9 configuration is missing"
        val harness = CoreHarness(
            this,
            script = script,
            ledger = ledger,
            renderer = RecordingRenderer(decoderFactories = listOf(RendererFactory(script, ledger, reason))),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.renderer!!.count > 0, "the backend's decoder plays the item")
        val lines = harness.core.diagnosticsDump().lines()
        assertTrue("the backend's" in lines.single { it.startsWith("videoDecoder") })
        assertEquals("  passed over: the view's own: $reason", lines.single { "passed over" in it })
        // The script's sound names no channel layout, which has nothing to do with the picture.
        val warnings = harness.core.warningHistory().map { it.warning }.filterNot { it is PlaybackWarning.ChannelLayoutUnknown }
        assertEquals(emptyList(), warnings)
        harness.close()
    }

    /** A change of variant stays in the decoder, so the decoder learns the largest one at the start (#1411). */
    @Test
    fun aFactoryLearnsTheSizeOfTheLargestVariant() = runTest {
        val variants = listOf(640 to 360, 3840 to 2160, 1920 to 1080)
            .mapIndexed { index, (width, height) -> StreamVariant(index, bitrate = 1_000_000L * width, width = width, height = height) }
        val script = MediaScript(durationUs = 5_000_000, variants = variants)
        val ledger = LeakLedger()
        val factory = RendererFactory(script, ledger)
        val harness = CoreHarness(
            this,
            script = script,
            ledger = ledger,
            renderer = RecordingRenderer(decoderFactories = listOf(factory)),
        )
        harness.openWithRenderer()
        assertEquals(listOf<VideoSize?>(VideoSize(3840, 2160)), factory.streams.map { it.largestVideoSize })
        harness.close()
    }

    /** A codec plans for the pictures it must decode each second, which the speed changes (#1413). */
    @Test
    fun theDecoderLearnsEachChangeOfTheSpeed() = runTest {
        val script = MediaScript(durationUs = 30_000_000)
        val ledger = LeakLedger()
        val factory = RendererFactory(script, ledger)
        val harness = CoreHarness(
            this,
            script = script,
            ledger = ledger,
            renderer = RecordingRenderer(decoderFactories = listOf(factory)),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(emptyList(), factory.speeds, "a new decoder starts at normal speed")
        harness.core.setSpeed(2.0)
        harness.run(2.seconds)
        harness.core.setSpeed(1.0)
        harness.run(2.seconds)
        assertEquals(listOf(2.0, 1.0), factory.speeds)
        harness.close()
    }

    @Test
    fun aListWithoutTheRenderersKindGoesToTheBackendWithNoWarning() =
        preferring(HwdecPolicy.Prefer(listOf(HwdecKind.VideoToolbox)), dumpNames = "the backend's")
}
