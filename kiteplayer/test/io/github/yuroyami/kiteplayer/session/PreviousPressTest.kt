package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PreviousPress
import io.github.yuroyami.kiteplayer.previousPress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The system's previous button starts the song again, or goes back one near its start (#424). */
@OptIn(KitePlayerInternalApi::class)
class PreviousPressTest {

    @Test
    fun tenSecondsIntoTheSecondItemStartsItAgain() {
        assertEquals(PreviousPress.Restart, previousPress(10.seconds, canSeek = true, hasPrevious = true, isLive = false))
    }

    @Test
    fun oneSecondIntoTheSecondItemGoesBackOne() {
        assertEquals(PreviousPress.GoBack, previousPress(1.seconds, canSeek = true, hasPrevious = true, isLive = false))
        assertEquals(PreviousPress.GoBack, previousPress(2999.milliseconds, canSeek = true, hasPrevious = true, isLive = false))
        assertEquals(PreviousPress.Restart, previousPress(3.seconds, canSeek = true, hasPrevious = true, isLive = false))
    }

    @Test
    fun theFirstItemOrASingleFileStartsAgainAtAnyPosition() {
        for (position in listOf(Duration.ZERO, 1.seconds, 10.seconds)) {
            assertEquals(PreviousPress.Restart, previousPress(position, canSeek = true, hasPrevious = false, isLive = false), "at $position")
        }
    }

    @Test
    fun anItemThatCannotSeekCanOnlyGoBack() {
        assertEquals(PreviousPress.GoBack, previousPress(10.seconds, canSeek = false, hasPrevious = true, isLive = false))
        assertEquals(PreviousPress.Nothing, previousPress(10.seconds, canSeek = false, hasPrevious = false, isLive = false))
    }

    @Test
    fun theButtonIsOfferedWheneverAPressDoesSomething() {
        assertTrue(state(canSeek = true, hasPrevious = false).offersPrevious, "a single seekable file can start again")
        assertTrue(state(canSeek = false, hasPrevious = true).offersPrevious)
        assertFalse(state(canSeek = false, hasPrevious = false).offersPrevious, "a lone live stream has nothing to go back to")
    }

    // A queue keeps its track buttons on the lock screen; only a lone item gets the interval pair (#836).
    @Test
    fun theIntervalButtonsAreOfferedOnlyWithNoTrackToGoTo() {
        assertTrue(state(canSeek = true, hasPrevious = false).offersSkipInterval, "a lone seekable item")
        assertFalse(state(canSeek = true, hasPrevious = true).offersSkipInterval, "an item after another in a queue")
        assertFalse(state(canSeek = true, hasPrevious = false, hasNext = true).offersSkipInterval, "the first item of a queue")
        assertFalse(state(canSeek = false, hasPrevious = false).offersSkipInterval, "a live stream cannot skip")
    }

    private fun state(canSeek: Boolean, hasPrevious: Boolean, hasNext: Boolean = false) = MediaSessionState(
        phase = MediaSessionPhase.Playing,
        position = 10.seconds,
        duration = 60.seconds,
        speed = 1.0,
        canSeek = canSeek,
        hasVideo = false,
        title = null,
        artist = null,
        album = null,
        hasNext = hasNext,
        hasPrevious = hasPrevious,
    )

    @Test
    fun aLiveChannelAlwaysGoesBackAndTheFirstOneStartsAgain() {
        assertEquals(PreviousPress.GoBack, previousPress(25.seconds, canSeek = true, hasPrevious = true, isLive = true))
        assertEquals(PreviousPress.Restart, previousPress(25.seconds, canSeek = true, hasPrevious = false, isLive = true))
    }
}
