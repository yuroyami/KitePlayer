package io.github.yuroyami.kiteplayer.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

/** A fetch that finds no server, in a browser and in Node (#1802). */
class FailedFetchTest {

    @Test
    fun aClosedPortFailsInWordsOfThePlayer() = runTest {
        withContext(Dispatchers.Default) {
            val failure = assertFailsWith<KtorMediaIoException> {
                KtorMediaIo.open("http://127.0.0.1:9/film.mkv", policy = HttpReaderPolicy(maxReconnects = 0, retryOpenFor = Duration.ZERO)).close()
            }
            assertTrue("cannot reach the server of film.mkv" in failure.message.orEmpty(), failure.message)
        }
    }
}
