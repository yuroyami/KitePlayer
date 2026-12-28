package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** What an HLS stream carries for the app (#1590). */
class SessionDataTest {

    private val title = HlsSessionData("com.test.title", "A film", "en")
    private val lyrics = HlsSessionData("com.test.lyrics", uri = "https://cdn.test/lyrics.json")

    /** A reader of the item that has one file beside it, and says what it was asked for. */
    private class Beside(private val files: Map<String, ByteArray>) {
        val asked = mutableListOf<String>()
        val factory = MediaIoFactory {
            val root = MediaIo.ofBytes(ByteArray(4)).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo? {
                    asked += uri
                    return files[uri]?.let { MediaIo.ofBytes(it).open() }
                }
            }
        }
    }

    @Test
    fun theEntriesAreInTheStateAndAnAddressLoadsWhenAsked() = runTest {
        val files = Beside(mapOf("https://cdn.test/lyrics.json" to byteArrayOf(1, 2, 3)))
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(title, lyrics)))
        assertFailsWith<IllegalStateException> { harness.core.loadSessionData(lyrics) }
        harness.core.open(MediaItem("scripted://media", io = files.factory))
        assertEquals(listOf(title, lyrics), harness.core.snapshots.value.sessionData)
        assertEquals(emptyList(), files.asked, "nothing is loaded by itself")
        assertContentEquals(byteArrayOf(1, 2, 3), harness.core.loadSessionData(lyrics))
        assertFailsWith<IllegalArgumentException> { harness.core.loadSessionData(title) }
        val missing = assertFailsWith<PlaybackException> { harness.core.loadSessionData(lyrics.copy(uri = "https://cdn.test/gone")) }
        assertIs<PlaybackError.SourceUnavailable>(missing.error)
        harness.core.stop()
        assertEquals(emptyList(), harness.core.snapshots.value.sessionData)
        harness.close()
    }

    /** A reader of the app can end its own wait with a cancellation, which must not cancel the caller (#589). */
    @Test
    fun aReaderThatGivesUpIsAnErrorAndCancelsNobody() = runTest {
        val gaveUp = MediaIoFactory { withTimeout(1.seconds) { awaitCancellation() } }
        val silent = MediaIoFactory { awaitCancellation() }
        val failures = listOf(gaveUp, silent).map { factory ->
            val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(lyrics)))
            var opens = 0
            harness.core.open(MediaItem("scripted://media", io = { if (opens++ == 0) MediaIo.ofBytes(ByteArray(4)).open() else factory.open() }))
            withTimeoutOrNull(10.minutes) { runCatching { harness.core.loadSessionData(lyrics) }.exceptionOrNull() }.also { harness.close() }
        }
        assertEquals(2, failures.count { it is PlaybackException }, "$failures")
    }

    /** A close ends the read, and the call says that the player is closed. */
    @Test
    fun aCloseEndsTheReadAndClosesItsReader() = runTest {
        var closed = 0
        val stuck = MediaIoFactory {
            val root = MediaIo.ofBytes(ByteArray(4)).open()!!
            object : MediaIo by root {
                override suspend fun openRelated(uri: String): MediaIo = object : MediaIo by root {
                    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = awaitCancellation()
                    override fun close() { closed++ }
                }
            }
        }
        val config = PlayerConfig(buffer = BufferPolicy(stallTimeout = 1.hours))
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(lyrics)), config = config)
        harness.core.open(MediaItem("scripted://media", io = stuck))
        val load = async { runCatching { harness.core.loadSessionData(lyrics) }.exceptionOrNull() }
        harness.run(1.seconds)
        assertEquals(0, closed)
        harness.close()
        harness.run(1.seconds)
        assertEquals(1, closed)
        assertIs<IllegalStateException>(load.await())
        assertFalse(load.await() is CancellationException)

        val again = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(lyrics)), config = config)
        again.core.open(MediaItem("scripted://media", io = stuck))
        val dropped = launch { again.core.loadSessionData(lyrics) }
        again.run(1.seconds)
        dropped.cancelAndJoin()
        again.run(1.seconds)
        assertEquals(2, closed, "the caller gave up")
        again.close()
    }

    @Test
    fun aStreamFromAServerReadsNoFileOfThisDevice() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 10_000_000, sessionData = listOf(title)))
        harness.core.open(MediaItem("https://cdn.test/master.m3u8"))
        for (address in listOf("file:///etc/hosts", "/etc/hosts")) {
            val refused = assertFailsWith<PlaybackException> { harness.core.loadSessionData(HlsSessionData("x", uri = address)) }
            assertEquals(true, "addresses on the web" in refused.message.orEmpty(), refused.message)
        }
        harness.close()
    }
}
