package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A subtitle track whose lines the app gives while the film plays (#1637). */
class SubtitleLineTrackTest {

    private fun line(text: String, from: Duration, to: Duration) = SubtitleCue.Text(text, from, to)

    private fun KitePlayer.showing(): List<String> = subtitleCues.value.map { (it as SubtitleCue.Text).plainText }

    private suspend fun TestScope.player(script: MediaScript = MediaScript(durationUs = 60_000_000)): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        return harness to KitePlayer(harness.core)
    }

    @Test
    fun aLineAddedHalfASecondBeforeItsTimeShowsAtItsTime() = runTest {
        val (harness, player) = player()
        val track = player.addSubtitleTrack("Live captions", language = "en")
        val info = player.state.value.tracks.subtitles.single()
        assertEquals(track.id, info.id)
        assertEquals("Live captions" to "en", info.title to info.language)
        assertEquals(track.id, player.state.value.tracks.selectedSubtitle)
        player.play()
        harness.run(4_500.milliseconds)
        val start = player.position() + 500.milliseconds
        val _ = track.add(line("now", start, start + 1.seconds))
        while (player.showing().isEmpty()) harness.run(5.milliseconds)
        assertTrue(player.position() - start in Duration.ZERO..40.milliseconds, "it showed at ${player.position()} and not at $start")
        assertTrue("now" in harness.output.rasterizedCueTexts.last())
        harness.run(1.seconds)
        assertEquals(emptyList(), player.showing())
        harness.close()
    }

    @Test
    fun aLineOnTheScreenChangesThere() = runTest {
        for (paused in listOf(false, true)) {
            val (harness, player) = player()
            val track = player.addSubtitleTrack("Live captions")
            val numbers = track.addAll(listOf(line("one", 1.seconds, 9.seconds), line("two", 20.seconds, 21.seconds)))
            player.play()
            harness.run(2.seconds)
            if (paused) player.pause()
            harness.run(200.milliseconds)
            assertEquals(listOf("one"), player.showing())
            assertTrue(track.change(numbers[0], line("one and more", 1.seconds, 9.seconds)))
            harness.run(100.milliseconds)
            assertEquals(listOf("one and more"), player.showing(), "paused $paused")
            assertTrue("one and more" in harness.output.rasterizedCueTexts.last())
            // A shorter end counts from now on too.
            assertTrue(track.change(numbers[0], line("one", 1.seconds, 1_500.milliseconds)))
            harness.run(100.milliseconds)
            assertEquals(emptyList(), player.showing(), "paused $paused")
            assertTrue(track.remove(numbers[1]))
            assertFalse(track.remove(numbers[1]))
            assertFalse(track.change(numbers[1], line("two", 20.seconds, 21.seconds)))
            harness.close()
        }
    }

    @Test
    fun aLineWhoseTimeHasPassedShowsAfterASeekBack() = runTest {
        val (harness, player) = player()
        val track = player.addSubtitleTrack("Live captions")
        player.play()
        harness.run(6.seconds)
        val _ = track.add(line("late", 2.seconds, 4.seconds))
        harness.run(100.milliseconds)
        assertEquals(emptyList(), player.showing())
        player.seek(3.seconds)
        harness.run(100.milliseconds)
        assertEquals(listOf("late"), player.showing())
        harness.close()
    }

    @Test
    fun anOpenLineEndsWhereTheNextStarts() = runTest {
        val (harness, player) = player()
        val track = player.addSubtitleTrack("Live captions")
        val _ = track.add(SubtitleCue.Text(1_000_000, SubtitleCue.OPEN_END, listOf(StyledSpan("still speaking"))))
        player.play()
        harness.run(5.seconds)
        assertEquals(listOf("still speaking"), player.showing())
        val _ = track.add(line("next", 6.seconds, 7.seconds))
        harness.run(1_500.milliseconds)
        assertEquals(listOf("next"), player.showing())
        harness.close()
    }

    @Test
    fun theDelayTheSecondLineAndTheListTreatItAsAnyTrack() = runTest {
        val film = listOf(SubtitleCue.Text("film", 1.seconds, 30.seconds))
        val (harness, player) = player(MediaScript(durationUs = 60_000_000, subtitleCues = film))
        val track = player.addSubtitleTrack("Mine", select = false)
        assertTrue(player.state.value.tracks.selectedSubtitle != track.id)
        val _ = track.add(line("mine", 3.seconds, 5.seconds))
        val _ = player.selectSecondarySubtitle(track.id)
        player.setSubtitleDelay(1.seconds)
        player.play()
        harness.run(3_500.milliseconds)
        assertEquals(listOf("film"), player.showing())
        harness.run(1.seconds)
        assertEquals(setOf("film", "mine"), player.showing().toSet())
        val _ = track.add(line("more", 4.seconds, 5.seconds))
        harness.run(1.seconds)
        assertEquals(setOf("film", "mine", "more"), player.showing().toSet())
        assertEquals(listOf("mine", "more"), player.subtitleLines(track.id).first().lines.map { it.plainText })
        // The app can write one more at any time.
        assertFalse(player.subtitleLines(track.id).first().isComplete)
        assertEquals(listOf("mine", "more"), player.readSubtitleLines(track.id).lines.map { it.plainText })
        harness.close()
    }

    @Test
    fun theTimesAreTheTimesOfAClip() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.open(MediaItem("scripted://one", clip = MediaClip(20.seconds, 40.seconds)))
        val track = player.addSubtitleTrack("Mine")
        val _ = track.add(line("in the clip", 1.seconds, 3.seconds))
        player.play()
        harness.run(2.seconds)
        assertEquals(listOf("in the clip"), player.showing())
        assertEquals(listOf(1_000_000L), player.subtitleLines(track.id).first().lines.map { it.startMicros })
        harness.close()
    }

    @Test
    fun theTrackIsThereWhenTheQueueComesBackAndNotInAMemento() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")))
        val track = player.addSubtitleTrack("Mine")
        val _ = track.add(line("kept", 1.seconds, 20.seconds))
        assertTrue(player.memento().asProperties().none { (key, value) -> "Subtitle" in key && "lines" in value })
        player.next()
        harness.run(100.milliseconds)
        assertEquals(emptyList(), player.state.value.tracks.subtitles)
        player.previous()
        harness.run(100.milliseconds)
        assertEquals(track.id, player.state.value.tracks.selectedSubtitle)
        player.play()
        harness.run(3.seconds)
        assertEquals(listOf("kept"), player.showing())
        harness.close()
    }

    @Test
    fun whatCannotBeIsRefused() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        assertFailsWith<IllegalStateException> { player.addSubtitleTrack("Mine") }
        harness.openWithRenderer()
        val track = player.addSubtitleTrack("Mine")
        assertFailsWith<IllegalArgumentException> { track.add(line("backwards", 3.seconds, 2.seconds)) }
        assertFailsWith<IllegalArgumentException> { track.addAll(listOf(line("good", 1.seconds, 2.seconds), line("early", (-1).seconds, 2.seconds))) }
        assertEquals(emptyList(), track.lines)
        assertFailsWith<IllegalArgumentException> { player.reloadExternalSubtitle(track.id) }
        harness.close()
    }

    /** A file with one line, "Hello", from the first second to the fifth. */
    private fun file(name: String) = SubtitleSource("memory://$name.srt", io = MediaIo.ofBytes("1\n00:00:01,000 --> 00:00:05,000\nHello\n\n".encodeToByteArray()))

    private val film = (0 until 200).map { SubtitleCue.Text(it * 300_000L, it * 300_000L + 250_000L, listOf(StyledSpan("film $it"))) }

    private fun KitePlayer.filesOfTheQueue() = state.value.queue.map { item -> item.externalSubtitles.map { it.uri } }

    // The withdrawal of the add ran in the next item, whose own file had the same id (#1637).
    @Test
    fun aTrackWhoseItemLeavesTakesNothingFromTheNextOne() = runTest {
        for (own in listOf(true, false)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, subtitleCues = film))
            val player = KitePlayer(harness.core)
            harness.core.attachRenderer(checkNotNull(harness.renderer))
            player.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two", externalSubtitles = listOf(file("two")))))
            player.play()
            harness.run(500.milliseconds)
            // The selection of the track waits for the seek.
            player.requestSeek(20.seconds)
            val adding = async { runCatching { if (own) player.addSubtitleTrack("Mine").id else player.addExternalSubtitle(file("added")) } }
            val next = async { player.next() }
            assertTrue(adding.await().exceptionOrNull() is IllegalStateException, "own $own: ${adding.await()}")
            next.await()
            harness.run(1.seconds)
            assertEquals(listOf(emptyList(), listOf("memory://two.srt")), player.filesOfTheQueue(), "own $own")
            assertEquals(1, player.state.value.tracks.subtitles.count { it.id.value < 0 }, "own $own")
            harness.close()
        }
    }

    // It went onto the interstitial and was gone when the film returned (#1637).
    @Test
    fun aTrackAddedDuringAnInterstitialShowsWhenTheFilmReturns() = runTest {
        for (at in listOf(0.seconds, 2.seconds)) for (own in listOf(true, false)) for (withStream in listOf(true, false)) {
            val case = "at $at, own $own, with a stream $withStream"
            val harness = CoreHarness(this, script = MediaScript(durationUs = 6_000_000, subtitleCues = if (withStream) film else emptyList()))
            val player = KitePlayer(harness.core)
            harness.core.attachRenderer(checkNotNull(harness.renderer))
            val ad = Interstitial(at = at, assets = listOf(MediaItem("scripted://ad")))
            player.openQueue(listOf(MediaItem("scripted://film", externalSubtitles = listOf(file("first")), interstitials = listOf(ad)), MediaItem("scripted://two")))
            player.play()
            harness.run(at + 1.seconds)
            assertTrue(player.interstitial.value != null, case)
            val listed = player.state.value.tracks.subtitles
            val id = if (own) {
                player.addSubtitleTrack("Mine").also { val _ = it.add(line("Hello", 1.seconds, 5.seconds)) }.id
            } else {
                player.addExternalSubtitle(file("added"))
            }
            harness.run(1.seconds)
            assertTrue(player.interstitial.value != null, case)
            assertEquals(listed, player.state.value.tracks.subtitles, "$case: it is listed among the interstitial's own")
            assertTrue("Hello" !in player.showing(), "$case: the interstitial shows it")
            while (player.interstitial.value != null || player.position() < at + 1_500.milliseconds) harness.run(50.milliseconds)
            assertEquals(id, player.state.value.tracks.selectedSubtitle, case)
            assertEquals(2, player.state.value.tracks.subtitles.count { it.id.value < 0 }, case)
            assertEquals(listOf("Hello"), player.showing(), case)
            assertEquals(2, player.filesOfTheQueue().first().size, case)
            harness.close()
        }
    }

    // Nobody had its handle (#1637).
    @Test
    fun aCallerThatLeavesTakesItsTrackAlong() = runTest {
        for (turns in 0..40) {
            val (harness, player) = player(MediaScript(durationUs = 60_000_000, subtitleCues = film))
            player.play()
            harness.run(500.milliseconds)
            player.requestSeek(20.seconds)
            val before = player.state.value.tracks.selectedSubtitle
            val adding = launch { val _ = player.addSubtitleTrack("Mine") }
            repeat(turns) { yield() }
            adding.cancel()
            harness.run(2.seconds)
            if (adding.isCancelled) {
                assertTrue(player.state.value.tracks.subtitles.none { it.title == "Mine" }, "after $turns turns it is listed")
                assertEquals(0, player.state.value.media?.externalSubtitles?.size, "after $turns turns the item has it")
                assertEquals(before, player.state.value.tracks.selectedSubtitle, "after $turns turns the film's own does not show")
            }
            harness.close()
        }
    }
}
