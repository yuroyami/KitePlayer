@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The rules every reader of a network share follows, against a scripted server. */
class RemoteFileMediaIoTest {

    private class Lost : Exception("the server closed the connection")
    private class Stale : Exception("a stale file handle")
    private class Final : Exception("access denied")

    private class Script(var bytes: ByteArray) {
        val asked = mutableListOf<Pair<Long, Int>>()
        var opens = 0
        var closes = 0
        var beforeRead: suspend (Int) -> Unit = {}

        fun open(): RemoteFile = object : RemoteFile {
            init {
                opens++
            }

            override val fileSize = bytes.size.toLong()
            override val readChunk = 1 shl 20
            override var data = ByteArray(0)
            override val dataStart = 3

            override suspend fun read(offset: Long, length: Int): Int {
                asked += offset to length
                beforeRead(asked.size)
                if (offset >= bytes.size) return -1
                val part = bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
                data = ByteArray(3) + part
                return part.size
            }

            override fun close() {
                closes++
            }
        }

        fun io(reconnectFor: Duration = 30.seconds): RemoteFileMediaIo = RemoteFileMediaIo(
            open(), "smb://nas/film.mkv", Dispatchers.Default, reconnectFor, ::open,
            classify = {
                when (it) {
                    is Final -> RemoteFailure.Final
                    is Stale -> RemoteFailure.Stale
                    else -> RemoteFailure.Lost
                }
            },
            reasonOf = { it.message.orEmpty() },
        )
    }

    private suspend fun RemoteFileMediaIo.take(count: Int): ByteArray {
        val into = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = read(into, at, count - at)
            if (read < 0) return into.copyOf(at)
            at += read
        }
        return into
    }

    @Test
    fun theFirstReadAfterAnOpenOrASeekIsSmallAndTheNextOnesGrow() = runTest {
        val script = Script(ByteArray(4 shl 20) { it.toByte() })
        script.io().use { io ->
            assertContentEquals(script.bytes.copyOf(1 shl 20), io.take(1 shl 20))
            assertEquals(listOf(65_536, 131_072, 262_144, 524_288, 1 shl 20), script.asked.map { it.second })
            io.seek(3_000_000)
            assertContentEquals(script.bytes.copyOfRange(3_000_000, 3_000_100), io.take(100))
            assertEquals(3_000_000L to 65_536, script.asked.last())
        }
    }

    @Test
    fun aLostConnectionIsOpenedAgainAtTheSamePlaceAndReported() = runTest {
        val script = Script(ByteArray(200_000) { (it * 7).toByte() })
        val warnings = mutableListOf<PlaybackWarning>()
        script.io().use { io ->
            io.setWarningSink { warnings += it }
            script.beforeRead = { if (it in 2..3) throw Lost() }
            assertContentEquals(script.bytes, io.take(200_000))
        }
        assertEquals(3, script.opens)
        assertEquals(3, script.closes, "a connection was left open")
        val reported = warnings.filterIsInstance<PlaybackWarning.SourceReconnecting>()
        assertEquals(listOf(1, 2), reported.map { it.attempt })
        assertTrue(reported.all { "closed the connection" in it.message }, "$reported")
    }

    @Test
    fun aServerThatStaysAwayFailsTheReadOnceTheTimeIsSpent() = runTest {
        val script = Script(ByteArray(200_000))
        script.io(reconnectFor = 300.milliseconds).use { io ->
            script.beforeRead = { throw Lost() }
            val failure = assertFailsWith<MediaIoException> { io.take(10) }
            assertEquals("smb://nas/film.mkv: the server closed the connection", failure.message)
        }
    }

    @Test
    fun aStaleFileIsOpenedAgainOnceAndARefusalNever() = runTest {
        val stale = Script(ByteArray(200_000) { it.toByte() })
        stale.io().use { io ->
            stale.beforeRead = { if (it == 1) throw Stale() }
            assertContentEquals(stale.bytes.copyOf(10), io.take(10))
            io.seek(100_000)
            stale.beforeRead = { throw Stale() }
            assertFailsWith<MediaIoException> { io.take(10) }
        }
        assertEquals(3, stale.opens)
        val refused = Script(ByteArray(200_000))
        refused.io().use { io ->
            refused.beforeRead = { throw Final() }
            assertFailsWith<MediaIoException> { io.take(10) }
        }
        assertEquals(1, refused.opens)
    }

    @Test
    fun aCutReadKeepsTheConnection() = runTest {
        val script = Script(ByteArray(200_000) { it.toByte() })
        script.io().use { io ->
            val reading = CompletableDeferred<Unit>()
            script.beforeRead = {
                if (it == 1) {
                    reading.complete(Unit)
                    awaitCancellation()
                }
            }
            val read = launch { io.take(10) }
            reading.await()
            read.cancelAndJoin()
            io.seek(50_000)
            assertContentEquals(script.bytes.copyOfRange(50_000, 50_010), io.take(10))
            assertEquals(1, script.opens)
        }
    }

    @Test
    fun aFileThatGrowsReadsOnPastItsOldEnd() = runTest {
        val script = Script(ByteArray(1_000) { 1 })
        script.io().use { io ->
            assertEquals(1_000, io.take(2_000).size)
            assertEquals(-1, io.read(ByteArray(10), 0, 10))
            script.bytes = ByteArray(1_500) { 2 }
            assertContentEquals(ByteArray(500) { 2 }, io.take(2_000))
            assertEquals(1_500, io.size)
        }
    }

    @Test
    fun whatAnOpenMadeIsClosedWhenItsCallerIsGone() = runTest {
        var closed = 0
        val opened = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val opening = launch(start = CoroutineStart.UNDISPATCHED) {
            assertFailsWith<CancellationException> {
                openOn(Dispatchers.Default) {
                    opened.complete(Unit)
                    // As a blocking connect does, this ends by itself and not by the cancel.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                    AutoCloseable { closed++ }
                }
            }
        }
        opened.await()
        opening.cancel()
        release.complete(Unit)
        opening.join()
        assertEquals(1, closed)
    }
}
