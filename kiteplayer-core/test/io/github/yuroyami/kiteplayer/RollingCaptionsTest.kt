@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.CueDisplayAlign
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.CueRegion
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.nextScrollAfter
import io.github.yuroyami.kiteplayer.subtitle.scrolledAt
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Captions that push each other up in a region of rows (#1641). */
class RollingCaptionsTest {
    private val region = CueRegion("v", 0f, 0.82f, 1f, 0.18f, displayAlign = CueDisplayAlign.After, lines = 3, anchorY = 1f, scrollsUp = true)

    private fun line(at: Long, region: CueRegion = this.region) =
        SubtitleCue.Text(at * 1_000_000, 6_000_000, listOf(StyledSpan("line $at")), CueLayout(region = region))

    private suspend fun TestScope.risesOf(config: SubtitleConfig): List<Float> {
        val harness = CoreHarness(this, config = PlayerConfig(subtitles = config), script = MediaScript(durationUs = 6_000_000, subtitleCues = listOf(line(1), line(2))))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        assertEquals(listOf<SubtitleCue>(line(1), line(2)), harness.core.subtitleCues.value, "an app reads the lines as they are")
        val rises = harness.output.rasterizedCues.filter { it.size == 2 }.map { cues ->
            assertEquals(1f, (cues[0] as SubtitleCue.Text).layout.regionRise)
            (cues[1] as SubtitleCue.Text).layout.regionRise
        }
        harness.close()
        return rises
    }

    @Test
    fun theSecondLineComesUpInSteps() = runTest {
        val rises = risesOf(SubtitleConfig())
        assertTrue(rises.size in 8..14, "drew $rises")
        assertEquals(rises.sorted().distinct(), rises)
        assertTrue(rises.first() < 0.2f)
        assertEquals(1f, rises.last())
    }

    @Test
    fun aViewerWhoWantsLessMotionSeesTheRowsJump() = runTest {
        assertEquals(listOf(1f), risesOf(SubtitleConfig(reduceMotion = true)))
    }

    @Test
    fun onlyALineThatComesToOthersScrolls() {
        val alone = listOf<SubtitleCue>(line(1))
        assertSame(alone, alone.scrolledAt(1_100_000))
        assertNull(alone.nextScrollAfter(1_100_000))
        val still = region.copy(scrollsUp = false)
        val fixed = listOf<SubtitleCue>(line(1, still), line(2, still))
        assertSame(fixed, fixed.scrolledAt(2_100_000))
        val both = listOf<SubtitleCue>(line(1), line(2))
        assertSame(both, both.scrolledAt(2_433_000))
        assertNull(both.nextScrollAfter(2_433_000))
        // Each wait ends, so the scroll does.
        var at = 2_000_000L
        var steps = 0
        while (true) {
            val next = both.nextScrollAfter(at) ?: break
            assertTrue(next > at)
            at = next
            steps++
        }
        assertEquals(12, steps)
        assertTrue(at.milliseconds <= 2_433_000.milliseconds)
    }
}
