package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.PlaybackWarning
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds

/** A recording that a server is still writing, read to its end and on (#1482). */
class KtorMediaIoGrowthTest {
    private val server = FileServer()
    private val whole = ByteArray(188_376) { (it * 31 + 7).toByte() }
    private val chunk = ByteArray(65_536)

    @AfterTest
    fun cleanup() = server.close()

    /** The first [size] bytes are written, and as with a real server the tag moves with the size. */
    private fun written(size: Int) = server.put("/live.ts", whole.copyOf(size), type = "video/mp2t", tag = "\"$size\"")

    private suspend fun KtorMediaIo.readToTheEnd(): ByteArray {
        var all = ByteArray(0)
        while (true) {
            val count = read(chunk, 0, chunk.size)
            if (count < 0) return all
            all += chunk.copyOf(count)
        }
    }

    /** Reads until the reader looked again, which it does about once a second. */
    private suspend fun KtorMediaIo.readWhatWasAdded(): ByteArray {
        repeat(40) {
            val added = readToTheEnd()
            if (added.isNotEmpty()) return added
            delay(100.milliseconds)
        }
        return ByteArray(0)
    }

    @Test
    fun aReadAtTheEndFindsWhatTheServerAddedSince() = runBlocking<Unit> {
        written(188_000)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            io.followGrowth()
            assertContentEquals(whole.copyOf(188_000), io.readToTheEnd())
            written(188_188)
            assertContentEquals(whole.copyOfRange(188_000, 188_188), io.readWhatWasAdded())
            assertEquals(188_188L, io.size, "the size did not follow the file")
            written(188_376)
            assertContentEquals(whole.copyOfRange(188_188, 188_376), io.readWhatWasAdded())
        }
    }

    @Test
    fun aSeekInAFileThatGrewReadsOn() = runBlocking<Unit> {
        written(188_000)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            io.followGrowth()
            io.readToTheEnd()
            written(188_376)
            io.seek(1_000)
            assertContentEquals(whole.copyOfRange(1_000, 188_376), io.readToTheEnd())
        }
    }

    @Test
    fun anEndThatStaysCostsOneRequestASecond() = runBlocking<Unit> {
        written(1_000)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            io.followGrowth()
            io.readToTheEnd()
            server.take()
            repeat(5) { assertEquals(-1, io.read(chunk, 0, chunk.size)) }
            assertEquals(emptyList(), server.take(), "the server was asked again at once")
        }
    }

    @Test
    fun aFileThatIsNotMarkedAsGrowingKeepsItsEnd() = runBlocking<Unit> {
        written(188_000)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            io.readToTheEnd()
            written(188_376)
            server.take()
            assertEquals(-1, io.read(chunk, 0, chunk.size))
            assertEquals(emptyList(), server.take())
        }
    }

    @Test
    fun aFileThatBecameShorterIsAnotherFile() = runBlocking<Unit> {
        written(188_000)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            io.followGrowth()
            io.readToTheEnd()
            written(100_000)
            io.seek(1_000)
            val _ = assertFailsWith<KtorMediaIoException> { io.read(chunk, 0, chunk.size) }
        }
    }

    @Test
    fun aServerWithoutRangesSaysThatTheFileCannotGrow() = runBlocking<Unit> {
        server.put("/live.ts", whole.copyOf(1_000), ranged = false)
        KtorMediaIo.open("${server.root}/live.ts").use { io ->
            val warnings = mutableListOf<PlaybackWarning>()
            io.setWarningSink { warnings += it }
            io.followGrowth()
            assertEquals(listOf<PlaybackWarning>(PlaybackWarning.GrowthUnavailable("live.ts")), warnings)
        }
    }
}
