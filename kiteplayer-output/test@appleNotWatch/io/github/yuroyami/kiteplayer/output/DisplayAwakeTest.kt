package io.github.yuroyami.kiteplayer.output

import kotlin.test.Test
import kotlin.test.assertEquals

/** A Mac let its display sleep in the middle of a film on the two layer renderers (#1429). */
class DisplayAwakeTest {

    @Test
    fun aPictureKeepsTheDisplayAwakeUnlessTheAppSaysNot() {
        var now = 0L
        var told = 0
        val awake = DisplayAwake(clock = { now }, tell = { told++ })
        repeat(60) {
            awake.pictureShown()
            now += 16_000_000L
        }
        assertEquals(2, told, "once each half second")
        awake.wanted = false
        now += 5_000_000_000L
        awake.pictureShown()
        assertEquals(2, told)
        awake.wanted = true
        awake.pictureShown()
        assertEquals(3, told)
    }
}
