@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.onItemTime
import io.github.yuroyami.kiteplayer.internal.timedBy
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** A line whose words light up as they are sung (#1639). */
class KaraokeLineTest {
    private val grey = 0xFF777777.toInt()
    private val white = 0xFFFFFFFF.toInt()
    private val style = CueStyle(unsungColor = grey)
    private val line = SubtitleCue.Text(
        1_000_000, 4_000_000,
        listOf(StyledSpan("la ", style, 0), StyledSpan("li ", style, 700_000), StyledSpan("lu", style, 1_400_000)),
    )

    @Test
    fun eachWordChangesItsColourWhenItIsSung() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 6_000_000, subtitleCues = listOf(line)))
        harness.openWithRenderer()
        harness.core.play()
        val drawn = harness.output.rasterizedCues
        for ((until, sung) in listOf(1_300 to 1, 1_900 to 2, 2_600 to 3)) {
            harness.run(until.milliseconds - harness.core.position())
            val colours = (drawn.last().single() as SubtitleCue.Text).spans.map { it.style.primaryColor }
            assertEquals(List(3) { if (it < sung) white else grey }, colours, "at ${harness.core.position()}")
            assertEquals(listOf<SubtitleCue>(line), harness.core.subtitleCues.value, "an app reads the line as it is")
        }
        assertEquals(3, drawn.count { cues -> cues.isNotEmpty() } - 1, "one draw for each change, after the rehearsal")
        harness.close()
    }

    @Test
    fun theWordsStayInPlaceWhenTheLineMoves() {
        fun offsets(cue: SubtitleCue.Text?) = cue?.spans?.map { it.wordOffsetMicros }
        assertEquals(listOf<Long?>(0, 200_000, 900_000), offsets(line.onItemTime(1_500_000)), "an item that starts inside the line")
        assertEquals(listOf<Long?>(0, 700_000, 1_400_000), offsets(line.onItemTime(500_000)))
        assertEquals(listOf<Long?>(0, 1_400_000, 2_800_000), offsets(line.timedBy(SubtitleTiming(stretch = 2.0))))
    }
}
