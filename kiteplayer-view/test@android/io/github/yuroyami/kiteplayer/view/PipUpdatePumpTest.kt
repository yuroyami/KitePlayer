package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * When fresh picture-in-picture parameters are worth pushing.
 *
 * Auto-enter is the reason this is not simply "push every time". The OS reads the flag from the
 * parameters it was last given, so a value built while the player was paused disables auto-enter
 * for the rest of the session. The status becoming Playing has to push, and a status change that
 * nothing can see must not.
 */
class PipUpdatePumpTest {

    @Test
    fun `an open with no size yet still pushes a first value`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        val first = pump.next(null, PlaybackStatus.Opening)
        assertEquals(PipUpdate(PipAspect(16, 9), autoEnter = false), first)
    }

    @Test
    fun `the size arriving pushes the picture's own aspect`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(null, PlaybackStatus.Opening)
        assertEquals(
            PipUpdate(PipAspect(4, 3), autoEnter = false),
            pump.next(640f / 480f, PlaybackStatus.Paused),
        )
    }

    @Test
    fun `playing arms auto enter`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Paused)
        assertEquals(
            PipUpdate(PipAspect(16, 9), autoEnter = true),
            pump.next(1920f / 1080f, PlaybackStatus.Playing),
        )
    }

    @Test
    fun `a status change nothing can see pushes nothing`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Paused)
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Buffering))
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Opening))
    }

    @Test
    fun `the same values twice push once`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Playing)
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Playing))
    }

    @Test
    fun `a turned picture pushes a turned aspect`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Playing)
        assertEquals(
            PipUpdate(PipAspect(9, 16), autoEnter = true),
            pump.next(1080f / 1920f, PlaybackStatus.Playing),
        )
    }

    @Test
    fun `turning auto enter off never arms it`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = false)
        assertEquals(
            PipUpdate(PipAspect(16, 9), autoEnter = false),
            pump.next(1920f / 1080f, PlaybackStatus.Playing),
        )
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Paused))
    }

    @Test
    fun `leaving playing disarms auto enter again`() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Playing)
        assertEquals(
            PipUpdate(PipAspect(16, 9), autoEnter = false),
            pump.next(1920f / 1080f, PlaybackStatus.Paused),
        )
    }

    /** Home during a stall or right after a seek still opens the window (#1421). */
    @Test
    fun bufferingWithPlayAskedForKeepsAutoEnterArmed() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        pump.next(1920f / 1080f, PlaybackStatus.Playing, playRequested = true)
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Buffering, playRequested = true))
        assertEquals(
            PipUpdate(PipAspect(16, 9), autoEnter = false),
            pump.next(1920f / 1080f, PlaybackStatus.Buffering, playRequested = false),
        )
    }

    @Test
    fun anEndedVideoOpensNoWindow() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        assertEquals(false, pump.next(1920f / 1080f, PlaybackStatus.Ended, playRequested = true)?.autoEnter)
    }

    /** A turn to full screen moves the picture, and the transition starts where it was last told (#1421). */
    @Test
    fun aMovedPicturePushesItsNewPlace() {
        val pump = PipUpdatePump(autoEnterWhilePlaying = true)
        val portrait = PipRect(0, 200, 1080, 808)
        val fullScreen = PipRect(0, 0, 2400, 1080)
        pump.next(1920f / 1080f, PlaybackStatus.Playing, sourceRect = portrait)
        assertNull(pump.next(1920f / 1080f, PlaybackStatus.Playing, sourceRect = portrait))
        assertEquals(
            PipUpdate(PipAspect(16, 9), autoEnter = true, sourceRect = fullScreen),
            pump.next(1920f / 1080f, PlaybackStatus.Playing, sourceRect = fullScreen),
        )
    }
}
