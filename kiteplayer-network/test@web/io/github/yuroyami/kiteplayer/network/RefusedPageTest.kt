@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Why a browser kept the page from an address (#1783). Reads `scripts/web-tests/probe.mjs`, which only the browser run has. */
class RefusedPageTest {

    private fun inRealTime(body: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { body() } }

    private fun otherServerOrNull(): String? = refusedPageServer().ifEmpty { null }

    /** A policy that would try for minutes, so a test that ends soon shows that nothing was tried again. */
    private val patient = HttpReaderPolicy(maxReconnects = 50, retryOpenFor = 100.seconds)

    @Test
    fun aServerThatRefusesThePageIsNamedAndNotAskedAgain() = inRealTime {
        val server = otherServerOrNull() ?: return@inRealTime
        val started = TimeSource.Monotonic.markNow()
        val failure = assertFailsWith<KtorMediaIoException> { KtorMediaIo.open("$server/kite-probe/private/film.mp4?token=secret", policy = patient).close() }
        assertEquals(SourceFailureReason.PageNotAllowed, failure.reason)
        assertFalse(failure.retryable)
        val said = failure.message.orEmpty()
        assertTrue("film.mp4" in said && refusedPageOrigin() in said && "secret" !in said, said)
        assertTrue(started.elapsedNow() < 20.seconds, "it took ${started.elapsedNow()}")
    }

    @Test
    fun aSegmentOnAServerThatRefusesThePageSaysSo() = inRealTime {
        val server = otherServerOrNull() ?: return@inRealTime
        KtorMediaIo.open("$server/kite-probe/plain/ranges", policy = patient).use { playlist ->
            val failure = assertFailsWith<KtorMediaIoException> { assertNotNull(playlist.openRelated("$server/kite-probe/private/1.ts")).close() }
            assertEquals(SourceFailureReason.PageNotAllowed, failure.reason)
        }
    }

    @Test
    fun aClosedPortIsNoRefusal() = inRealTime {
        val failure = assertFailsWith<KtorMediaIoException> {
            KtorMediaIo.open("http://127.0.0.1:9/film.mkv", policy = HttpReaderPolicy(maxReconnects = 0, retryOpenFor = 0.seconds)).close()
        }
        assertTrue(failure.reason != SourceFailureReason.PageNotAllowed && failure.reason != SourceFailureReason.InsecureAddress, "${failure.reason}")
    }
}

private fun refusedPageServer(): String = js(
    """
    (typeof location !== 'undefined' && globalThis.__karma__ && globalThis.__karma__.config && globalThis.__karma__.config.kiteProbe
      ? 'http://' + (location.hostname === 'localhost' ? '127.0.0.1' : 'localhost') + ':' + location.port : '')
    """,
)

private fun refusedPageOrigin(): String = js("location.origin")
