package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** A Matroska file stores a line once, at its start, so a seek into a line does not read it again (#1387). */
class SeekKeepsTheLineTest {

    private fun line(startUs: Long, endUs: Long, text: String) = SubtitleCue.Text(startUs, endUs, listOf(StyledSpan(text)))

    private suspend fun TestScope.playedTo(millis: Long, vararg lines: SubtitleCue): CoreHarness {
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 7_000_000, subtitleCues = lines.toList()),
            config = PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("eng"))),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(millis.milliseconds)
        return harness
    }

    private val CoreHarness.shown: List<String>
        get() = core.subtitleCues.value.filterIsInstance<SubtitleCue.Text>().map { it.plainText }

    private val long = line(500_000, 5_000_000, "from 0.5 s to 5 s")

    @Test
    fun aSkipBackInsideALineKeepsTheLine() = runTest {
        val harness = playedTo(3_000, long)
        harness.core.seek(Pts(2_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("from 0.5 s to 5 s"), harness.shown)
        harness.close()
    }

    @Test
    fun aScreenshotWhilePausedKeepsTheLine() = runTest {
        val harness = playedTo(3_000, long)
        harness.core.pause()
        harness.run(200.milliseconds)
        harness.core.captureFrame()
        harness.run(300.milliseconds)
        assertEquals(listOf("from 0.5 s to 5 s"), harness.shown)
        harness.close()
    }

    @Test
    fun oneFrameBackKeepsTheLine() = runTest {
        val harness = playedTo(3_000, long)
        harness.core.pause()
        harness.run(200.milliseconds)
        harness.core.stepFrame(StepDirection.Backward)
        harness.run(300.milliseconds)
        assertEquals(listOf("from 0.5 s to 5 s"), harness.shown)
        harness.close()
    }

    /** The reads after the seek bring the lines after the keyframe again, and each shows once. */
    @Test
    fun aLineThatIsReadAgainShowsOnce() = runTest {
        val harness = playedTo(3_000, long, line(2_500_000, 4_000_000, "one"), line(2_500_000, 4_000_000, "two"), line(3_500_000, 4_500_000, "later"))
        harness.core.seek(Pts(2_600_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("from 0.5 s to 5 s", "one", "two"), harness.shown)
        harness.run(1_000.milliseconds)
        assertEquals(listOf("from 0.5 s to 5 s", "one", "two", "later"), harness.shown)
        harness.close()
    }
}
