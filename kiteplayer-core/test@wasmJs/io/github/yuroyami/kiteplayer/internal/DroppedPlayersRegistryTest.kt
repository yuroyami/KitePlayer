package io.github.yuroyami.kiteplayer.internal

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals

/** The registry of the browser takes a Kotlin object and tells its number back (#1816). */
class DroppedPlayersRegistryTest {
    private class Held

    private val told = ArrayList<String>()

    private fun drop() {
        val _ = whenDropped(Held()) { told += "dropped" }
        whenDropped(Held()) { told += "cancelled" }.cancel()
    }

    @Test
    fun aDroppedObjectIsToldAndACancelledOneIsNot() = runTest {
        // The collector runs on request only under `node --expose-gc`. `scripts/web-tests/run.py` passes that.
        drop()
        if (!canCollect()) return@runTest
        withContext(Dispatchers.Default) {
            repeat(100) {
                collectNow()
                delay(10)
                if (told.isNotEmpty()) return@withContext
            }
        }
        assertEquals(listOf("dropped"), told)
    }
}

@JsFun("() => typeof globalThis.gc === 'function'")
private external fun canCollect(): Boolean

@JsFun("() => { globalThis.gc() }")
private external fun collectNow()
