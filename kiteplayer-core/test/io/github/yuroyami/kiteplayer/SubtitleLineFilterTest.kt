package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An app changes the lines of subtitles before they show (#1638). */
class SubtitleLineFilterTest {
    private val placed = CueLayout(positionX = 0.25f, positionY = 0.75f)
    private val film = listOf(
        SubtitleCue.Text("oh damn it", 2.seconds, 4.seconds, layout = placed),
        SubtitleCue.Text("far", 20.seconds, 22.seconds),
    )

    private fun KitePlayer.showing(): List<String> = subtitleCues.value.map { (it as SubtitleCue.Text).plainText }

    private suspend fun TestScope.player(filter: SubtitleLineFilter): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, subtitleCues = film))
        harness.openWithRenderer()
        val player = KitePlayer(harness.core)
        val _ = player.selectTrack(TrackKind.Subtitle, player.state.value.tracks.subtitles.single().id)
        player.setSubtitleLineFilter(filter)
        return harness to player
    }

    @Test
    fun aWordIsHiddenAndTheLineKeepsItsPlace() = runTest {
        val asked = mutableListOf<String>()
        val (harness, player) = player { track, line ->
            asked += "${track.kind} ${line.plainText}"
            listOf(line.mapText { it.replace("damn", "****") })
        }
        player.play()
        harness.run(3.seconds)
        assertEquals(listOf("oh **** it"), player.showing())
        assertEquals(placed, (player.subtitleCues.value.single() as SubtitleCue.Text).layout)
        assertTrue("oh **** it" in harness.output.rasterizedCueTexts.last())
        assertTrue(harness.output.rasterizedCueTexts.none { "oh damn it" in it }, "the line showed as it was first")
        assertEquals(listOf("Subtitle oh damn it"), asked, "a line 17 seconds away is asked about too early, or one twice")
        // The kept answer serves a seek back.
        player.seek(2.seconds)
        harness.run(500.milliseconds)
        assertEquals(listOf("oh **** it"), player.showing())
        assertEquals(1, asked.count { "damn" in it })
        assertEquals("oh damn it", player.subtitleLines(player.state.value.tracks.selectedSubtitle!!).first().lines.first().plainText)
        harness.close()
    }

    @Test
    fun aSecondLineIsAddedAndAnotherHidden() = runTest {
        val (harness, player) = player { _, line ->
            if (line.plainText == "far") emptyList() else listOf(line, line.withText("translated"))
        }
        player.play()
        harness.run(3.seconds)
        assertEquals(listOf("oh damn it", "translated"), player.showing())
        harness.run(18.seconds)
        assertEquals(emptyList(), player.showing())
        harness.close()
    }

    @Test
    fun aLateAnswerReplacesTheLineOnTheScreen() = runTest {
        for (paused in listOf(false, true)) {
            val (harness, player) = player { _, line ->
                delay(3.seconds)
                listOf(line.withText("late"))
            }
            player.play()
            harness.run(2_300.milliseconds)
            assertEquals(listOf("oh damn it"), player.showing())
            if (paused) player.pause()
            harness.run(1.seconds)
            assertEquals(listOf("late"), player.showing(), "paused $paused")
            assertTrue("late" in harness.output.rasterizedCueTexts.last())
            harness.close()
        }
    }

    @Test
    fun aCallThatFailsLeavesTheLineAndOneThatHangsDoesNotStopTheOthers() = runTest {
        val (harness, player) = player { _, line ->
            if (line.plainText == "far") listOf(line.withText("near")) else error("no network")
        }
        player.play()
        harness.run(3.seconds)
        assertEquals(listOf("oh damn it"), player.showing())
        harness.run(18.seconds)
        assertEquals(listOf("near"), player.showing())
        player.setSubtitleLineFilter(null)
        harness.run(100.milliseconds)
        assertEquals(listOf("far"), player.showing())
        harness.close()
    }

    @Test
    fun theLinesOfTheAppGoThroughItToo() = runTest {
        val (harness, player) = player { track, line -> listOf(line.withText("${track.title}: ${line.plainText}")) }
        val track = player.addSubtitleTrack("Mine")
        val number = track.add(SubtitleCue.Text("one", 1.seconds, 9.seconds))
        player.play()
        harness.run(2.seconds)
        assertEquals(listOf("Mine: one"), player.showing())
        assertTrue(track.change(number, SubtitleCue.Text("two", 1.seconds, 9.seconds)))
        harness.run(200.milliseconds)
        assertEquals(listOf("Mine: two"), player.showing())
        harness.close()
    }
}
