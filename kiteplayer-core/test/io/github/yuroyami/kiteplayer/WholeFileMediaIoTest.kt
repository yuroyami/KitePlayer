package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.WholeFileMediaIo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the reader that keeps a file which arrives once reads and refuses (#1800). */
class WholeFileMediaIoTest {
    private class Once(val bytes: ByteArray, override val size: Long?) : MediaIo {
        var given = 0
        override val seekable: Boolean get() = false
        override val isForwardOnlyFile: Boolean get() = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (given == bytes.size) return -1
            val count = minOf(length, 8_192, bytes.size - given)
            bytes.copyInto(into, offset, given, given + count)
            given += count
            return count
        }
        override suspend fun seek(position: Long) = error("the source cannot seek")
        override fun close() = Unit
    }

    private fun bytes(count: Int) = ByteArray(count) { (it * 31 + it / 256).toByte() }

    private suspend fun WholeFileMediaIo.take(count: Int): ByteArray {
        val into = ByteArray(count)
        var at = 0
        while (at < count) {
            val read = read(into, at, count - at)
            if (read < 0) break
            at += read
        }
        return into.copyOf(at)
    }

    @Test
    fun readsAnyPlaceOfAKeptFile() = runTest {
        val all = bytes(3_000_000)
        val source = Once(all, all.size.toLong())
        val io = WholeFileMediaIo(source, 4_000_000, "film").apply { prepare() }
        assertTrue(io.seekable)
        io.seek(2_900_000)
        assertEquals(0, io.take(10).size, "the open waits for no far place")
        io.opened()
        for (place in listOf(2_900_000, 5, 262_140, 1_500_000)) {
            io.seek(place.toLong())
            assertTrue(io.take(1_000).contentEquals(all.copyOfRange(place, place + 1_000)), "at $place")
        }
        io.seek(3_000_000)
        assertEquals(-1, io.read(ByteArray(8), 0, 8))
        assertEquals(3_000_000, io.upstreamBytesRead.value)
    }

    @Test
    fun aFileThatIsNotKeptPassesThroughWhole() = runTest {
        val all = bytes(600_000)
        for (size in listOf(all.size.toLong(), null)) {
            val io = WholeFileMediaIo(Once(all, size), 500_000, "film").apply { prepare() }
            io.opened()
            assertFalse(io.seekable)
            assertTrue(io.take(700_000).contentEquals(all))
        }
    }

    @Test
    fun anMp4ThatLiesAboutItsMediaIsRefusedAtTheLimit() = runTest {
        // The media box says that it is small, and the index never comes.
        val head = byteArrayOf(0, 0, 0, 16) + "ftypisom".encodeToByteArray() + ByteArray(4) + byteArrayOf(0, 0, 1, 0) + "mdat".encodeToByteArray()
        val source = Once(head + bytes(3_000_000), null)
        val io = WholeFileMediaIo(source, 1_000_000, "film").apply { prepare() }
        assertTrue(io.seekable)
        io.seek(2_000_000)
        assertFailsWith<PlaybackException> { io.take(10) }
        assertTrue(source.given < 1_100_000)
    }
}
