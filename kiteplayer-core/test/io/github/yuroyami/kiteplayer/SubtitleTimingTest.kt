package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlin.math.absoluteValue
import kotlin.math.roundToLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Subtitles made for a film with another picture rate (#1762). */
class SubtitleTimingTest {

    private fun line(text: String, start: Duration, end: Duration = start + 2.seconds) = SubtitleCue.Text(text, start, end)

    /** The place of picture [number] in a version with [rate] pictures a second. */
    private fun at(number: Long, rate: Double) = (number * 1_000_000 / rate).roundToLong().microseconds

    @Test
    fun aFileForTwentyFivePicturesStaysWithAFilmOfTwoHours() {
        val rates = SubtitleRates.From25To23976
        val timing = SubtitleTiming(stretch = rates.stretch)
        for (picture in 0L..172_000L step 1_000L) {
            val off = (timing.shownAt(at(picture, rates.madeFor)) - at(picture, rates.film)).inWholeMicroseconds.absoluteValue
            assertTrue(off <= 10, "picture $picture is $off microseconds off")
        }
        for (pair in SubtitleRates.entries) {
            val back = SubtitleRates.entries.single { it.madeFor == pair.film && it.film == pair.madeFor }
            assertEquals(1.0, pair.stretch * back.stretch, 1e-12)
        }
    }

    @Test
    fun twoLinesGiveTheStretchAndTheDelay() {
        val made = SubtitleTiming(7.seconds, SubtitleRates.From25To23976.stretch)
        val first = 2.minutes
        val last = 95.minutes
        val found = SubtitleTiming.fromTwoLines(first, made.shownAt(first), last, made.shownAt(last))
        assertEquals(made.stretch, found.stretch, 1e-8)
        assertTrue((made.delay - found.delay).absoluteValue < 1.milliseconds, "${found.delay}")
        assertEquals(found, SubtitleTiming.fromTwoLines(last, made.shownAt(last), first, made.shownAt(first)).copy(delay = found.delay))
        assertFailsWith<IllegalArgumentException> { SubtitleTiming.fromTwoLines(first, first, first, last) }
        // The later line shown first.
        assertFailsWith<IllegalArgumentException> { SubtitleTiming.fromTwoLines(first, last, last, first) }
        assertFailsWith<IllegalArgumentException> { SubtitleTiming(stretch = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { SubtitleTiming(stretch = 0.0) }
    }

    /** The time at which a line shows belongs to that line, and the moment before it does not. */
    @Test
    fun theTimeWhereALineShowsLeadsBackToTheLine() {
        val stretches = SubtitleRates.entries.map { it.stretch } + listOf(SubtitleTiming.STRETCH_MIN, 0.4, 1.0, 1.5, SubtitleTiming.STRETCH_MAX)
        for (timing in stretches.map { SubtitleTiming(1500.milliseconds, it) }) {
            for (start in 1_001L..7_200_000_000L step 1_237_567L) {
                val list = SubtitleLines(TrackId(1), listOf(line("one", start.microseconds)), isComplete = true)
                val shown = timing.shownAt(start.microseconds)
                assertEquals(0, list.indexAt(shown, timing), "$timing at $start")
                assertEquals(-1, list.indexAt(shown - 1.microseconds, timing), "$timing before $start")
            }
        }
    }

    private suspend fun TestScope.playing(vararg files: SubtitleSource, script: MediaScript = MediaScript(durationUs = 7_200_000_000)): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = script)
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.open(MediaItem("scripted://one", externalSubtitles = files.toList()))
        return harness to player
    }

    private fun file(name: String, vararg lines: Pair<Int, String>, timing: SubtitleTiming = SubtitleTiming()): SubtitleSource {
        fun clock(second: Int) = "${(second / 3600).toString().padStart(2, '0')}:${(second / 60 % 60).toString().padStart(2, '0')}:${(second % 60).toString().padStart(2, '0')},000"
        val text = lines.withIndex().joinToString("") { (n, line) -> "${n + 1}\n${clock(line.first)} --> ${clock(line.first + 2)}\n${line.second}\n\n" }
        return SubtitleSource("memory://$name.srt", selectImmediately = true, io = MediaIo.ofBytes(text.encodeToByteArray()), timing = timing)
    }

    private fun KitePlayer.showing() = subtitleCues.value.map { (it as SubtitleCue.Text).plainText }

    @Test
    fun aLineAnHourInShowsWhereTheStretchPutsIt() = runTest {
        val (harness, player) = playing(file("made-for-25", 3600 to "an hour in", 5000 to "later"))
        val shown = 3600.seconds * SubtitleRates.From25To23976.stretch
        val _ = player.seek(shown + 500.milliseconds, SeekMode.Precise)
        harness.run(200.milliseconds)
        assertEquals(emptyList(), player.showing(), "it was two and a half minutes ago")
        player.setSubtitleStretch(SubtitleRates.From25To23976.stretch)
        harness.run(200.milliseconds)
        assertEquals(listOf("an hour in"), player.showing())
        assertEquals(SubtitleRates.From25To23976.stretch, player.state.value.subtitleStretch)
        // A jump to the next line lands where that line shows, and the step of the delay counts from there.
        val _ = player.seekToSubtitleLine(1)
        val next = 5000.seconds * SubtitleRates.From25To23976.stretch
        assertTrue((player.position() - next).absoluteValue < 50.milliseconds, "${player.position()} and not $next")
        assertEquals(0, player.subtitleLines(player.state.value.tracks.selectedSubtitle!!).first().indexAt(next - 1.seconds, player.state.value.subtitleTiming))
        assertFailsWith<IllegalArgumentException> { player.setSubtitleStretch(-1.0) }
        harness.close()
    }

    @Test
    fun aLineChangesAtItsTimeWhilePlaying() = runTest {
        val (harness, player) = playing(file("made", 2 to "one", 4 to "two"))
        player.setSubtitleStretch(1.5)
        player.setSubtitleDelay(1.seconds)
        player.play()
        val starts = mutableMapOf<String, Duration>()
        repeat(900) {
            harness.run(10.milliseconds)
            for (text in player.showing()) if (text !in starts) starts[text] = player.position()
        }
        // Two seconds become three and four become six, each with the delay of one.
        assertEquals(setOf("one", "two"), starts.keys)
        assertTrue((starts.getValue("one") - 4.seconds).absoluteValue < 60.milliseconds, "$starts")
        assertTrue((starts.getValue("two") - 7.seconds).absoluteValue < 60.milliseconds, "$starts")
        harness.close()
    }

    @Test
    fun theSecondTrackAndOneFileHaveATimingOfTheirOwn() = runTest {
        val fitted = file("fitted", 100 to "fitted", timing = SubtitleTiming(5.seconds, 1.2))
        val (harness, player) = playing(file("second", 100 to "second"), fitted)
        val (second, first) = player.state.value.tracks.all.filter { it.kind == TrackKind.Subtitle }.map { it.id }
        player.selectTrack(TrackKind.Subtitle, first)
        val _ = player.selectSecondarySubtitle(second)
        val _ = player.seek(126.seconds, SeekMode.Precise)
        harness.run(200.milliseconds)
        assertEquals(listOf("fitted"), player.showing())
        player.setSecondarySubtitleStretch(1.25)
        harness.run(200.milliseconds)
        assertEquals(setOf("fitted", "second"), player.showing().toSet())
        // The list gives the lines of a fitted file where they show.
        assertEquals(125_000_000L, player.subtitleLines(first).first().lines.single().startMicros)
        val kept = player.memento()
        assertEquals(1.25, kept.secondarySubtitleStretch)
        assertEquals(1.0, kept.subtitleStretch)
        harness.close()
    }

    @Test
    fun theLinesOfTheFilmItselfFollowToo() = runTest {
        val script = MediaScript(durationUs = 60_000_000, subtitleCues = listOf(line("inside", 4.seconds, 5.seconds)))
        val (harness, player) = playing(script = script)
        player.setSubtitleStretch(1.5)
        player.play()
        harness.run(5.seconds)
        assertEquals(emptyList(), player.showing())
        harness.run(1_500.milliseconds)
        assertEquals(listOf("inside"), player.showing())
        harness.close()
    }

    /** Lines at places that lose a microsecond when a time is multiplied and divided again. */
    @Test
    fun aPausedPlayerAtTheStartOfALineShowsItAndRests() = runTest {
        val stretch = SubtitleRates.From23976To25.stretch
        // Each of them shows at the time of a picture.
        val starts = listOf(1_520_629L, 3_084_704L, 5_387_370L)
        val lines = starts.mapIndexed { n, start -> line("line $n", start.microseconds, start.microseconds + 1.seconds) }
        val (harness, player) = playing(
            script = MediaScript(durationUs = 20_000_000, keyframeIntervalUs = 416_670, videoFrameDurationUs = 41_667, subtitleCues = lines),
        )
        player.setSubtitleStretch(stretch)
        harness.run(200.milliseconds)
        for ((n, start) in starts.withIndex()) {
            val _ = player.seek(SubtitleTiming(stretch = stretch).shownAt(start.microseconds), SeekMode.Precise)
            harness.run(100.milliseconds)
            assertEquals(listOf("line $n"), player.showing(), "at ${player.position()}")
            val before = harness.core.loopPasses
            harness.run(100.milliseconds)
            val passes = harness.core.loopPasses - before
            assertTrue(passes < 50, "$passes passes in 100 ms of a pause")
        }
        harness.close()
    }

    /** A container stores a line once, so what a seek throws away does not come back. */
    @Test
    fun aSeekKeepsTheLineOfTheSecondTrackByItsOwnTiming() = runTest {
        val script = MediaScript(durationUs = 12_000_000, subtitleCues = listOf(line("inside", 500.milliseconds, 9.seconds)))
        val (harness, player) = playing(file("beside", 100 to "beside"), script = script)
        val subtitles = player.state.value.tracks.all.filter { it.kind == TrackKind.Subtitle }
        val beside = checkNotNull(player.state.value.tracks.selectedSubtitle)
        val _ = player.selectSecondarySubtitle(subtitles.first { it.id != beside }.id)
        player.setSubtitleStretch(0.1)
        player.play()
        harness.run(6.seconds)
        assertEquals(listOf("inside"), player.showing())
        val _ = player.seek(5.seconds, SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("inside"), player.showing())
        harness.close()
    }

    /** The lines of a clip count from the clip, and the stretch from the start of the file, as the picture rates ask. */
    @Test
    fun theListOfAClipFindsTheLineThatShows() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 7_200_000_000))
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        val lines = (0..60).map { 3600 + it * 5 to "line $it" }.toTypedArray()
        val item = MediaItem("scripted://one", externalSubtitles = listOf(file("made-for-25", *lines)), clip = MediaClip(3500.seconds, 7000.seconds))
        player.open(item)
        player.setSubtitleStretch(SubtitleRates.From25To23976.stretch)
        val shown = 3700.seconds * SubtitleRates.From25To23976.stretch - 3500.seconds
        val _ = player.seek(shown + 500.milliseconds, SeekMode.Precise)
        harness.run(300.milliseconds)
        assertEquals(listOf("line 20"), player.showing())
        val list = player.subtitleLines(player.state.value.tracks.selectedSubtitle!!).first()
        assertEquals("line 20", list.lines[list.indexAt(player.position(), player.state.value.subtitleTiming)].plainText)
        harness.close()
    }
}
