@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Files of another server that lets every page read them and exposes no header (#1782). A browser then
 * hides `Content-Range` and `Accept-Ranges`. Reads `scripts/web-tests/probe.mjs`, which only the browser
 * run has.
 */
class HiddenHeadersTest {

    /** The test server under the loopback name that the page does not have, so it is another server to the browser. */
    private fun address(kind: String): String? = otherServer().ifEmpty { null }?.let { "$it/kite-probe/plain/$kind" }

    /** Runs [body] in real time: the reader's limits must not pass while the browser fetches. */
    private fun inRealTime(body: suspend () -> Unit) = runTest { withContext(Dispatchers.Default) { body() } }

    private suspend fun KtorMediaIo.bytesAt(position: Long): ByteArray {
        seek(position)
        val into = ByteArray(8)
        var filled = 0
        while (filled < into.size) filled += read(into, filled, into.size - filled).also { check(it > 0) { "ended at $filled" } }
        return into
    }

    private fun expected(position: Int): ByteArray = ByteArray(8) { ((position + it) % 251).toByte() }

    @Test
    fun aRangeAnswerWithNoVisibleRangeOpensAndSeeks() = inRealTime {
        val uri = address("ranges") ?: return@inRealTime
        KtorMediaIo.open(uri).use { io ->
            assertEquals(1000L, io.size)
            assertTrue(io.seekable)
            assertContentEquals(expected(0), io.bytesAt(0))
            assertContentEquals(expected(600), io.bytesAt(600))
        }
    }

    @Test
    fun aWholeAnswerSeeksOnceARangeProvedIt() = inRealTime {
        val uri = address("whole") ?: return@inRealTime
        KtorMediaIo.open(uri).use { io ->
            assertTrue(io.seekable)
            assertContentEquals(expected(600), io.bytesAt(600))
            assertContentEquals(expected(0), io.bytesAt(0))
        }
    }

    @Test
    fun aServerWithNoRangesStaysOneThatCannotSeek() = inRealTime {
        val uri = address("none") ?: return@inRealTime
        KtorMediaIo.open(uri).use { io -> assertFalse(io.seekable) }
    }

    /** Reads [io] to its end and returns how many bytes came, each of them checked. */
    private suspend fun readToTheEnd(io: MediaIo): Int {
        val into = ByteArray(700)
        var at = 0
        while (true) {
            val read = io.read(into, 0, into.size)
            if (read < 0) return at
            for (i in 0 until read) check(into[i] == ((at + i) % 251).toByte()) { "a wrong byte at ${at + i}" }
            at += read
        }
    }

    /** The server sends at most 1000 bytes for a request, and nothing says that these are not all (#1782). */
    @Test
    fun aServerThatAnswersInPartsIsReadToItsEnd() = inRealTime {
        val uri = address("parts") ?: return@inRealTime
        KtorMediaIo.open(uri, policy = HttpReaderPolicy(maxReconnects = 0)).use { io ->
            assertEquals(4500L, io.size)
            assertEquals(4500, readToTheEnd(io))
            assertContentEquals(expected(3700), io.bytesAt(3700))
            assertContentEquals(expected(1997), io.bytesAt(1997))
        }
    }

    @Test
    fun aSegmentThatComesInPartsIsReadToItsEnd() = inRealTime {
        val item = address("ranges") ?: return@inRealTime
        KtorMediaIo.open(item, policy = HttpReaderPolicy(maxReconnects = 0)).use { io ->
            assertNotNull(io.openRelated(address("parts")!!)).use { segment -> assertEquals(4500, readToTheEnd(segment)) }
        }
    }

    @Test
    fun aLengthThatDoesNotFitTheFileFailsTheRead() = inRealTime {
        val uri = address("short") ?: return@inRealTime
        KtorMediaIo.open(uri, policy = HttpReaderPolicy(maxReconnects = 0)).use { io ->
            assertFailsWith<KtorMediaIoException> { io.bytesAt(600) }
        }
    }
}

/** The address of the test server, or an empty text with none: in Node, and in a page that has no such server. */
private fun otherServer(): String = js(
    """
    (typeof location !== 'undefined' && globalThis.__karma__ && globalThis.__karma__.config && globalThis.__karma__.config.kiteProbe
      ? 'http://' + (location.hostname === 'localhost' ? '127.0.0.1' : 'localhost') + ':' + location.port : '')
    """,
)
