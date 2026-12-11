package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/**
 * A renderer whose decoders write the picture another way under the flash guard has its video
 * decoder built again when the guard changes (#562), as Android's native view needs: MediaCodec
 * writes into the view's Surface with the guard off and into a GL pass with it on.
 */
class FlashGuardDecoderRebuildTest {
    @Test
    fun aGuardChangeBuildsTheDecoderAgainWhereTheRendererAsks() = runTest {
        val script = MediaScript()
        val ledger = LeakLedger()
        val factory = RecordingVideoDecoderFactory { _, _ ->
            ScriptedVideoDecoder(script = script, ledger = ledger, faults = FaultPlan.None)
        }
        val renderer = RecordingRenderer(decoderFactories = listOf(factory))
        renderer.flashGuardChoosesDecoderOverride = true
        val harness = CoreHarness(this, script = script, ledger = ledger, renderer = renderer)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)
        assertEquals(1, factory.createCount)

        harness.core.post(CoreCommand.SetFlashGuard(FlashGuard.On, CompletableDeferred()))
        harness.run(300.milliseconds)
        assertEquals(2, factory.createCount, "turning the guard on did not build the decoder again")

        harness.core.post(CoreCommand.SetFlashGuard(FlashGuard.On, CompletableDeferred()))
        harness.run(300.milliseconds)
        assertEquals(2, factory.createCount, "the same mode again built the decoder again")

        harness.core.post(CoreCommand.SetFlashGuard(FlashGuard.Off, CompletableDeferred()))
        harness.run(300.milliseconds)
        assertEquals(3, factory.createCount, "turning the guard off did not build the decoder again")
        harness.close()
    }

    @Test
    fun aGuardChangeKeepsTheDecoderOfARendererThatDoesNotAsk() = runTest {
        val script = MediaScript()
        val ledger = LeakLedger()
        val factory = RecordingVideoDecoderFactory { _, _ ->
            ScriptedVideoDecoder(script = script, ledger = ledger, faults = FaultPlan.None)
        }
        val renderer = RecordingRenderer(decoderFactories = listOf(factory))
        val harness = CoreHarness(this, script = script, ledger = ledger, renderer = renderer)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(300.milliseconds)

        harness.core.post(CoreCommand.SetFlashGuard(FlashGuard.On, CompletableDeferred()))
        harness.run(300.milliseconds)
        assertEquals(1, factory.createCount)
        assertEquals(FlashGuard.On, renderer.flashGuard)
        harness.close()
    }
}
