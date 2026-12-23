package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/** The dispatcher of the player in a Web Worker (#1153). In Node an open message port keeps the process alive. */
class WebWorkDispatcherTest {

    @Test
    fun noTurnWaitsForABrowserTimer() = runTest {
        if (!hasWindow()) return@runTest
        withContext(MessageDispatcher()) {
            val order = mutableListOf<Int>()
            val started = TimeSource.Monotonic.markNow()
            // The engine's shape: one task queued at a time, each from the one before it.
            repeat(2_000) { yield() }
            val took = started.elapsedNow()
            assertTrue(took < 2.seconds, "2000 turns took $took, and timers of 4 ms take 8 s")
            for (n in 1..3) launch { order += n }
            delay(5)
            assertEquals(listOf(1, 2, 3), order)
        }
    }
}

private fun hasWindow(): Boolean = js("typeof window !== 'undefined'")
