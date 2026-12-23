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
        override val name: String = "the view's own"
        override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? {
            asked += hwdec
            refusal?.let { throw IllegalArgumentException(it) }
            val kinds = (hwdec as? HwdecPolicy.Prefer)?.order
            if (kinds != null && HwdecKind.MediaCodec !in kinds) return null
            return ScriptedVideoDecoder(script, ledger, FaultPlan.None)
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

    @Test
    fun aListWithoutTheRenderersKindGoesToTheBackendWithNoWarning() =
        preferring(HwdecPolicy.Prefer(listOf(HwdecKind.VideoToolbox)), dumpNames = "the backend's")
}
