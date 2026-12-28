package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What every platform's full screen has in common (#1700). It runs on the JVM alone, because Kotlin/Wasm cannot link a
 * test class that overrides an internal member of the module it tests.
 */
class KitePlayerFullScreenTest {

    private class Scripted(override val isAvailable: Boolean = true) : KitePlayerFullScreen() {
        val calls = ArrayList<String>()

        override fun show(turn: FullScreenTurn) {
            calls += "show $turn"
            changed(true)
        }

        override fun restore() {
            calls += "restore"
            changed(false)
        }

        override fun release() {
            calls += "release"
        }
    }

    @Test
    fun aPhoneTurnsForTheShapeOfTheFilm() {
        val screen = Scripted()
        for (video in listOf(VideoSize(1920, 1080), VideoSize(1080, 1920), VideoSize(500, 500), null)) {
            screen.enter(video)
            screen.leave()
        }
        assertEquals(listOf("Landscape", "Portrait", "AsHeld", "AsHeld"), screen.calls.filter { it.startsWith("show") }.map { it.removePrefix("show ") })
    }

    @Test
    fun aSecondEnterOrLeaveDoesNothing() {
        val screen = Scripted()
        screen.leave()
        screen.enter()
        screen.enter()
        assertTrue(screen.isFullScreen.value)
        screen.toggle()
        screen.leave()
        assertFalse(screen.isFullScreen.value)
        assertEquals(listOf("show AsHeld", "restore"), screen.calls)
    }

    @Test
    fun closingLeavesAndRefusesEveryLaterEnter() {
        val screen = Scripted()
        screen.enter()
        screen.close()
        screen.close()
        screen.enter()
        assertFalse(screen.isFullScreen.value)
        assertEquals(listOf("show AsHeld", "restore", "release"), screen.calls)
    }

    @Test
    fun nothingIsAskedOfASystemWithoutFullScreen() {
        val screen = Scripted(isAvailable = false)
        screen.toggle(VideoSize(1920, 1080))
        assertEquals(emptyList(), screen.calls)
    }
}
