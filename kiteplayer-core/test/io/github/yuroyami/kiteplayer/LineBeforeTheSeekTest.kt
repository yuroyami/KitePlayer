package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

/**
 * A seek to a place that was never read, inside a line that began before the keyframe (#1387). The
 * scripted file has a keyframe every 10 seconds and 2 minutes, and an open reads 30 seconds ahead.
 */
class LineBeforeTheSeekTest {

    private fun line(startUs: Long, endUs: Long, text: String) = SubtitleCue.Text(startUs, endUs, listOf(StyledSpan(text)))

    private val running = line(78_000_000, 86_000_000, "running")

    private fun script(
        vararg lines: SubtitleCue,
        storedOnce: Boolean = true,
        readDelayUs: Long = 0,
        more: List<ScriptedSubtitleTrack> = emptyList(),
    ) = MediaScript(
        durationUs = 120_000_000,
        keyframeIntervalUs = 10_000_000,
        subtitleCues = lines.toList(),
        additionalSubtitleTracks = more,
        subtitlesStoredOnce = storedOnce,
        recordable = true,
        readDelayUs = readDelayUs,
    )

    private suspend fun TestScope.opened(script: MediaScript): CoreHarness {
        val config = PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("eng")))
        val harness = CoreHarness(this, script = script, config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)
        return harness
    }

    private val CoreHarness.shown: List<String>
        get() = core.subtitleCues.value.filterIsInstance<SubtitleCue.Text>().map { it.plainText }

    @Test
    fun theLineThatRunsAtANewPlaceShows() = runTest {
        val over = line(76_000_000, 81_000_000, "over")
        val harness = opened(script(over, running, line(83_000_000, 84_000_000, "next")))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("running"), harness.shown)
        harness.run(1_500.milliseconds)
        assertEquals(listOf("running", "next"), harness.shown)
        harness.run(5.seconds)
        assertEquals(emptyList(), harness.shown)
        harness.close()
    }

    /** One seek there and one back, and the picture goes on through both without a hole or a repeat. */
    @Test
    fun theLookCostsTwoSeeksAndNoPicture() = runTest {
        val harness = opened(script(running))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        val before = harness.renderer!!.presentations.size
        harness.run(40.seconds)
        val source = harness.source
        assertEquals(listOf(82_000_000L, 70_000_000L), source.seekTargets.take(2))
        assertEquals(3, source.seeks, "the seek, the look and the way back: ${source.seekTargets}")
        val shown = harness.renderer!!.presentations.drop(before).map { it.pts.micros }
        assertTrue(shown.size > 800, "only ${shown.size} pictures were shown")
        shown.zipWithNext { a, b -> assertTrue(b - a in 1..80_000, "the picture went from $a to $b") }
        val warnings = harness.core.warningHistory().map { it.warning }
        assertEquals(emptyList(), warnings)
        harness.close()
    }

    @Test
    fun theSeekIsAsFastAsWithoutTheLook() = runTest {
        suspend fun timeOf(storedOnce: Boolean): Long {
            val harness = opened(script(running, storedOnce = storedOnce, readDelayUs = 2_000))
            val from = currentTime
            harness.core.seek(Pts(82_000_000), SeekMode.Precise)
            val took = currentTime - from
            harness.close()
            return took
        }
        assertEquals(timeOf(storedOnce = false), timeOf(storedOnce = true))
    }

    @Test
    fun aSourceThatGivesTheLineItselfIsLeftAlone() = runTest {
        val harness = opened(script(running, storedOnce = false))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(1, harness.source.seeks)
        assertEquals(emptyList(), harness.shown, "the line came from somewhere else than the look")
        harness.close()
    }

    /** The first look made this place known, and the start of the file was read from its beginning. */
    @Test
    fun aPlaceThatWasReadIsNotLookedAtAgain() = runTest {
        val harness = opened(script(running, line(2_000_000, 25_000_000, "early")))
        harness.core.seek(Pts(21_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("early"), harness.shown)
        assertEquals(1, harness.source.seeks, "the open had read all of it")
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(4, harness.source.seeks)
        harness.core.seek(Pts(84_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("running"), harness.shown)
        assertEquals(5, harness.source.seeks, "the same place was looked at twice: ${harness.source.seekTargets}")
        harness.close()
    }

    /** Two seconds of media take a second to read, so a look could never be back in time. */
    @Test
    fun aSlowLinkKeepsItsReadAhead() = runTest {
        // About 25 pictures and 47 blocks of sound a second.
        val harness = opened(script(running, readDelayUs = 7_000))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        val seeks = harness.source.seeks
        harness.run(9.seconds)
        assertEquals(seeks, harness.source.seeks, "the look took the reads away: ${harness.source.seekTargets}")
        harness.close()
    }

    @Test
    fun aSeekThatComesDuringTheLookWins() = runTest {
        val harness = opened(script(running, line(99_000_000, 104_000_000, "later"), readDelayUs = 100))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        while (harness.source.seeks < 2) harness.run(1.milliseconds)
        assertTrue(harness.core.seek(Pts(102_000_000), SeekMode.Precise) is SeekResult.Applied)
        harness.run(2.seconds)
        assertEquals(listOf("later"), harness.shown)
        assertTrue(harness.core.position().inWholeMilliseconds in 103_500L..104_500L, "at ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun aSecondSubtitleGetsItsLine() = runTest {
        val second = ScriptedSubtitleTrack(3, listOf(line(77_000_000, 85_000_000, "zweite")), language = "deu")
        val harness = opened(script(running, more = listOf(second)))
        assertTrue(harness.core.selectSecondarySubtitle(TrackId(3)) is TrackChange.Applied)
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(setOf("running", "zweite"), harness.shown.toSet())
        harness.close()
    }

    /** A Blu-ray picture states no end: it runs until the next one, which the look must find too. */
    @Test
    fun aPictureThatRunsShowsAndOneThatEndedDoesNot() = runTest {
        fun picture(startUs: Long, width: Int?) = SubtitleCue.Bitmap(
            startUs,
            SubtitleCue.OPEN_END,
            listOfNotNull(width).map { BitmapRegion(0, 0, it, 1, 100, 100, RgbaBitmap(it, 1, ByteArray(it * 4) { -1 })) },
        )
        suspend fun widthsAt(positionUs: Long): List<Int> {
            val harness = opened(script(picture(72_000_000, 1), picture(74_000_000, null), picture(77_000_000, 2), picture(83_000_000, null)))
            harness.core.seek(Pts(positionUs), SeekMode.Precise)
            harness.run(300.milliseconds)
            val widths = harness.core.subtitleCues.value.filterIsInstance<SubtitleCue.Bitmap>().flatMap { cue -> cue.regions.map { it.width } }
            harness.close()
            return widths
        }
        assertEquals(listOf(2), widthsAt(82_000_000))
        assertEquals(emptyList(), widthsAt(84_000_000))
    }

    @Test
    fun anOpenInTheMiddleOfALineShowsIt() = runTest {
        val config = PlayerConfig(subtitles = SubtitleConfig(preferredLanguages = listOf("eng")))
        val harness = CoreHarness(this, script = script(running), config = config)
        harness.renderer?.let { harness.core.attachRenderer(it) }
        harness.core.open(MediaItem("scripted://film", startPosition = 82.seconds))
        harness.run(300.milliseconds)
        assertEquals(listOf("running"), harness.shown)
        harness.close()
    }

    /** The way back is a seek, which would end a recording that began before it. */
    @Test
    fun aRecordingThatStartsDuringTheLookIsWhole() = runTest {
        val harness = opened(script(running, readDelayUs = 100))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        while (harness.source.seeks < 2) harness.run(1.milliseconds)
        harness.core.startRecording("/film.mkv")
        val seeks = harness.source.seeks
        harness.run(5.seconds)
        assertTrue(seeks >= 3, "the recording began before the reads were back")
        // The last one goes back to the picture on the screen, where the recording starts (#1842).
        assertEquals(4, harness.source.seeks)
        assertEquals(listOf("start /film.mkv"), harness.session.recordingSource!!.calls)
        harness.close()
    }

    @Test
    fun aStopDuringTheLookEndsClean() = runTest {
        val harness = opened(script(running, readDelayUs = 100))
        harness.core.seek(Pts(82_000_000), SeekMode.Precise)
        while (harness.source.seeks < 2) harness.run(1.milliseconds)
        val stop = launch { harness.core.stop() }
        harness.run(1.seconds)
        assertTrue(stop.isCompleted)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
        assertEquals(0, harness.ledger.doubleCloseCount)
    }
}
