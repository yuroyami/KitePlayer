package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A volume lowered for a prompt comes back when the focus it came with goes (#1455). */
class SessionFocusTest {

    private val target = FakeTarget()
    private val focus = SessionFocus(target, InterruptionPolicy())

    private fun status(status: PlaybackStatus) {
        if (focus.on(status) == true) focus.answered(FocusResult.Granted)
    }

    private fun promptThen(leaves: PlaybackStatus) {
        status(PlaybackStatus.Playing)
        focus.handle(InterruptionEvent.LostTransientCanDuck)
        assertTrue(target.duckLevel < 1f, "the prompt did not lower the volume")
        status(leaves)
        assertEquals(1f, target.duckLevel, "the volume stayed low after the focus went back")
        status(PlaybackStatus.Playing)
        assertEquals(1f, target.duckLevel, "the next item plays at a fifth of its volume")
    }

    @Test
    fun anItemThatEndsDuringAPromptLeavesTheNextOneLoud() = promptThen(PlaybackStatus.Ended)

    @Test
    fun aStopDuringAPromptLeavesTheNextItemLoud() = promptThen(PlaybackStatus.Idle)

    /** A callback already on its way when the focus went back lowers nothing for the next item. */
    @Test
    fun aLatePromptEndsWithTheNextRequest() {
        status(PlaybackStatus.Playing)
        status(PlaybackStatus.Ended)
        focus.handle(InterruptionEvent.LostTransientCanDuck)
        status(PlaybackStatus.Playing)
        assertEquals(1f, target.duckLevel)
    }

    @Test
    fun aPauseDuringAPromptKeepsTheVolumeLowUntilThePromptEnds() {
        status(PlaybackStatus.Playing)
        focus.handle(InterruptionEvent.LostTransientCanDuck)
        status(PlaybackStatus.Paused)
        status(PlaybackStatus.Playing)
        assertTrue(target.duckLevel < 1f)
        focus.handle(InterruptionEvent.Gained)
        assertEquals(1f, target.duckLevel)
    }

    @Test
    fun aClosedFocusReactsToNothing() {
        status(PlaybackStatus.Playing)
        assertTrue(focus.release())
        focus.handle(InterruptionEvent.Lost)
        assertEquals(emptyList(), target.calls)
    }
}
