package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The first line a process draws loads fonts, and neither the viewer nor a command waits for it (#1863). */
class SubtitleFirstLineTest {

    private fun cue(startMs: Long, endMs: Long, text: String) =
        SubtitleCue.Text(startMs * 1000, endMs * 1000, listOf(StyledSpan(text)))

    private val config = PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("eng")))

    private fun script() = MediaScript(
        durationUs = 8_000_000,
        subtitleCues = listOf(
            cue(1_000, 2_000, "first"),
            cue(3_000, 4_000, "second"),
        ),
    )

    @Test
    fun aLineIsDrawnBeforeOneIsDueAndNotShown() = runTest {
        val harness = CoreHarness(this, script = script(), config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(700.milliseconds)
        assertEquals(1, harness.output.rasterizedCueTexts.size, "the fonts are loaded once, before a line is due")
        assertTrue(harness.renderer!!.overlays.filterNotNull().all { it.images.isEmpty() }, "a line showed too soon")
        harness.run(600.milliseconds)
        assertTrue(listOf("first") in harness.output.rasterizedCueTexts, "the line that was due was not drawn")
        assertTrue(harness.renderer!!.overlays.filterNotNull().last().images.isNotEmpty())
        harness.close()
    }

    @Test
    fun noCommandWaitsForALineThatIsBeingDrawn() = runTest {
        val raster = GatedDispatcher(StandardTestDispatcher(testScheduler))
        val harness = CoreHarness(this, script = script(), config = config, rasterDispatcher = raster)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(700.milliseconds)
        assertNotNull(harness.core.snapshots.value.tracks.selectedSubtitle)
        raster.held = true
        try {
            harness.run(600.milliseconds)
            val off = async { harness.core.selectTrack(TrackKind.Subtitle, null) }
            harness.run(200.milliseconds)
            assertTrue(off.isCompleted, "turning subtitles off waited for the line")
        } finally {
            raster.held = false
        }
        harness.run(300.milliseconds)
        assertTrue(harness.renderer!!.overlays.filterNotNull().last().images.isEmpty(), "the withdrawn line showed")
        harness.close()
    }
}
