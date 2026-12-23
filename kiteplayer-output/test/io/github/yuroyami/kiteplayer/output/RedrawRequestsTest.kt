package io.github.yuroyami.kiteplayer.output

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A change that comes with a picture is drawn with it, and once (#1508). */
class RedrawRequestsTest {

    private var now = 1_000_000_000L
    private val requests = RedrawRequests { now }

    private fun frame(reached: Boolean = true) {
        val taken = requests.take()
        if (reached) requests.frameDrawn() else requests.putBack(taken)
    }

    @Test
    fun aCueThatComesWithAPictureIsDrawnOnce() {
        requests.askWithPicture()
        frame()
        assertFalse(requests.due())
        assertNull(requests.nanosUntilDue())
    }

    @Test
    fun aCueBetweenTwoPicturesWaitsForTheSecond() {
        frame()
        now += 5_000_000
        requests.askWithPicture()
        assertFalse(requests.due())
        now += 11_000_000
        frame()
        now += 1_000_000_000
        assertFalse(requests.due(), "the second picture carried it")
    }

    @Test
    fun aCueOverAHeldPictureIsDrawnAlone() {
        frame()
        now += 50_000_000
        requests.askWithPicture()
        assertEquals(150_000_000L, requests.nanosUntilDue())
        now += 150_000_000
        assertTrue(requests.due())
        assertFalse(requests.due(), "once")
        now += 1_000_000_000
        requests.askWithPicture()
        assertTrue(requests.due(), "a player paused for long shows it at once")
    }

    @Test
    fun withNoPictureNothingWaits() {
        requests.askWithPicture()
        assertTrue(requests.due(), "before the first picture")
        frame()
        requests.pictureGone()
        requests.askWithPicture()
        assertTrue(requests.due(), "after the picture was taken off")
    }

    @Test
    fun aNewSizeDoesNotWait() {
        frame()
        requests.ask()
        assertTrue(requests.due())
    }

    @Test
    fun aFrameThatFailedLeavesTheChangeOwed() {
        requests.askWithPicture()
        frame(reached = false)
        assertTrue(requests.due())
    }
}
