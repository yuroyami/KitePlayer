package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A renderer swap waits for a subtitle overlay that the raster lane is handing over (#1042).
 *
 * The raster lane publishes outside the video scheduler's quiesce, so a detach used to return while
 * the old renderer's overlay call still ran. The renderer here takes 300 ms to publish text.
 */
class RendererSwapOverlayTest {

    private fun harness(scope: kotlinx.coroutines.test.TestScope) = CoreHarness(
        scope,
        script = MediaScript(
            durationUs = 4_000_000,
            subtitleCues = listOf(SubtitleCue.Text(500_000, 3_500_000, listOf(StyledSpan("long")))),
        ),
        config = PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("eng")), progressInterval = 50.milliseconds),
        renderer = RecordingRenderer(overlayPublishDuration = 300.milliseconds),
    )

    @Test
    fun aDetachReturnsOnlyAfterTheOverlayCallInFlightEnds() = runTest {
        val harness = harness(this)
        val old = harness.renderer!!
        harness.openWithRenderer()
        harness.core.play()
        // The text publish starts at about 500 ms and runs until about 800 ms.
        harness.run(600.milliseconds)
        assertTrue(old.overlays.filterNotNull().none { it.images.isNotEmpty() }, "the text landed before the detach, so this proves nothing")
        harness.core.detachRenderer()
        val landed = old.overlays.size
        harness.run(1.seconds)
        assertEquals(landed, old.overlays.size, "an overlay call reached the old renderer after the detach returned: ${old.overlays}")
        harness.close()
    }

    @Test
    fun aNewRendererGetsTheTextOnScreen() = runTest {
        val harness = harness(this)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        val next = RecordingRenderer()
        harness.core.attachRenderer(next)
        harness.run(100.milliseconds)
        assertTrue(next.overlays.lastOrNull()?.images?.isNotEmpty() == true, "the new renderer shows no text: ${next.overlays}")
        harness.close()
    }
}
