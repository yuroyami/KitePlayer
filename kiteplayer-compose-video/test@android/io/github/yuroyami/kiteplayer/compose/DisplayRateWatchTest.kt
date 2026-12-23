package io.github.yuroyami.kiteplayer.compose

import kotlin.test.Test
import kotlin.test.assertEquals

/** The Compose picture paces against the display as it is now, not as it was at the start (#1418). */
class DisplayRateWatchTest {
    private val rates = mutableMapOf("phone" to 120f, "tablet" to 60f)
    private val listeners = mutableMapOf<String, () -> Unit>()
    private val told = mutableListOf<Float>()
    private val watch = DisplayRateWatch<String>(
        rateOf = { rates.getValue(it) },
        listen = { view, changed ->
            listeners[view] = changed;
            { listeners -= view }
        },
        tell = { told += it },
    )

    @Test
    fun aChangedDisplayIsToldWhileTheViewIsBound() {
        watch.follow("phone", 1)
        rates["phone"] = 60f
        listeners.getValue("phone")()
        assertEquals(listOf(120f, 60f), told)
        watch.leave(1)
        assertEquals(emptySet(), listeners.keys, "the listener outlived the view")
    }

    @Test
    fun theNewestViewIsFollowedAndTheOldOneLeavesNothing() {
        watch.follow("phone", 1)
        watch.follow("tablet", 2)
        assertEquals(setOf("tablet"), listeners.keys)
        // The old view says goodbye after the new one came, as a moved picture does.
        watch.leave(1)
        assertEquals(setOf("tablet"), listeners.keys)
        watch.close()
        assertEquals(emptySet(), listeners.keys)
    }

    @Test
    fun aViewWithNoBindingIsOnlyRead() {
        watch.follow("phone", null)
        assertEquals(listOf(120f), told)
        assertEquals(emptySet(), listeners.keys)
    }
}
