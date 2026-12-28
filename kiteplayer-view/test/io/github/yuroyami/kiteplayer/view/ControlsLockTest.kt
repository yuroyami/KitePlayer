@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.MediaItem
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The controls that are locked against touches (#1552). */
class ControlsLockTest {

    private val film = playingSnapshot(duration = 100).copy(media = MediaItem("film.mp4"))

    @Test
    fun aTouchShowsTheLockForAMomentAndOnlyALongPressOpensIt() = runTest {
        val player = ScriptedControlsPlayer(film)
        val model = controlsModel(player)
        assertTrue(SideButton.Lock in model.state.value.sideButtons())
        SideButton.Lock.act(model)
        fun shown() = model.state.value
        assertTrue(shown().locked && !shown().visible)
        assertEquals("Hold the lock to unlock", shown().lockText)
        advanceTimeBy(4.seconds)
        assertNull(shown().lockText)
        for (touch in listOf<() -> Unit>(model::toggleVisible, model::poke, { val _ = model.wake() })) {
            touch()
            assertEquals("Hold the lock to unlock", shown().lockText)
            assertFalse(shown().visible)
            model.hide()
        }
        // A key of the list does nothing but show the lock.
        assertTrue(model.key(PlayerControlsKey.K, shift = false, repeated = false, openMenu = {}, showShortcuts = {}))
        assertEquals(emptyList(), player.calls.filterNot { "inset" in it })
        model.holdLock(true)
        advanceTimeBy(300.milliseconds)
        model.holdLock(false)
        advanceTimeBy(1.seconds)
        assertTrue(shown().locked, "a short press does not open it")
        model.holdLock(true)
        advanceTimeBy(1.seconds)
        assertTrue(!shown().locked && shown().visible)
        assertNull(shown().lockText)
    }

    @Test
    fun theFirstWayBackAsksAndTheSecondLeaves() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(film))
        assertFalse(model.askBeforeLeaving(), "open controls let it leave")
        model.lock()
        assertTrue(model.askBeforeLeaving())
        assertEquals("Go back once more to leave", model.state.value.lockText)
        assertFalse(model.askBeforeLeaving())
        // The question is forgotten with its text.
        advanceTimeBy(4.seconds)
        assertTrue(model.askBeforeLeaving())
    }

    @Test
    fun underAScreenReaderAPressOpensIt() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(film))
        model.lock()
        model.screenReaderRuns = { true }
        model.toggleVisible()
        runCurrent()
        assertFalse(model.state.value.locked)
    }

    @Test
    fun anApplicationCanLeaveTheLockOut() = runTest {
        val model = controlsModel(ScriptedControlsPlayer(film))
        model.hiddenButtons = setOf(PlayerControlsStandardButton.Lock)
        assertFalse(SideButton.Lock in model.state.value.sideButtons())
    }
}
