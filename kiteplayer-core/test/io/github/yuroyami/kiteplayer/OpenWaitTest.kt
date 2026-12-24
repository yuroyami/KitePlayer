@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** An open ends when there is enough to start with, not at the end of a poll (#1794). */
class OpenWaitTest {

    @Test
    fun aFileThatIsReadyAtOnceOpensAtOnce() = runTest {
        val harness = CoreHarness(this)
        val before = currentTime
        harness.openWithRenderer()
        val took = currentTime - before
        harness.close()
        assertTrue(took <= 10, "the open of a file that answers at once took $took ms")
    }
}
