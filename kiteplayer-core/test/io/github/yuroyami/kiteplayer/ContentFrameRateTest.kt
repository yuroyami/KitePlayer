package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A renderer hears the rate a file states in time to ask its display before the first picture (#1400). */
class ContentFrameRateTest {

    @Test
    fun theStatedRateIsToldBeforeTheFirstPicture() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000))
        harness.openWithRenderer()
        val renderer = assertNotNull(harness.renderer)
        harness.core.play()
        harness.run(1.seconds)
        val (rate, picturesBefore) = renderer.frameRatesTold.first { it.first != null }
        assertEquals(1_000_000.0 / MediaScript().videoFrameDurationUs, rate)
        assertEquals(0, picturesBefore)
        harness.close()
    }

    @Test
    fun aRendererAttachedLaterHearsItToo() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000), renderer = null)
        harness.open()
        val late = RecordingRenderer()
        harness.core.attachRenderer(late)
        harness.run(100.milliseconds)
        assertEquals(1_000_000.0 / MediaScript().videoFrameDurationUs, late.frameRatesTold.last().first)
        harness.close()
    }
}
