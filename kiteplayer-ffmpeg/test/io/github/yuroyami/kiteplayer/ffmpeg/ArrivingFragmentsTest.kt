package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A segment read while it is written gives FFmpeg each fragment as soon as it has arrived (#1406). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ArrivingFragmentsTest {

    private val moof = Mp4Bytes.box("moof", ByteArray(40) { 1 })

    private fun mdat(of: Int, size: Int = 100) = Mp4Bytes.box("mdat", ByteArray(size) { of.toByte() })

    /** Bytes that come in [parts], the parts after the first [open] only once [gate] is open, at most [step] at a time. */
    private class Slow(parts: List<ByteArray>, private val open: Int, val gate: CompletableDeferred<Unit>, private val step: Int) : MediaIo {
        private val all = parts.fold(ByteArray(0)) { sum, part -> sum + part }
        private val held = parts.take(open).sumOf { it.size }
        private var at = 0
        override val size: Long? get() = all.size.toLong()
        override val seekable: Boolean get() = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (at == held) gate.await()
            if (at == all.size) return -1
            val count = minOf(length, step, (if (at < held) held else all.size) - at)
            all.copyInto(into, offset, at, at + count)
            at += count
            return count
        }
        override suspend fun seek(position: Long) = error("not asked for")
        override fun close() = Unit
    }

    /** As FFmpeg's `avio_read` does: asks until [count] bytes came or the stream ended. */
    private suspend fun MediaIo.fill(count: Int): ByteArray {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = read(out, filled, count - filled)
            if (read < 0) break
            filled += read
        }
        return out.copyOf(filled)
    }

    private fun boxes(bytes: ByteArray) = io.github.yuroyami.kiteplayer.mp4.Fmp4.boxes(bytes, 0, bytes.size)

    @Test
    fun aFragmentIsGivenBeforeTheNextOneExists() = runTest {
        for (step in listOf(1, 7, 100_000)) {
            val gate = CompletableDeferred<Unit>()
            val first = Mp4Bytes.box("styp", ByteArray(8)) + moof + mdat(5)
            val reader = ArrivingFragments(Slow(listOf(first, moof + mdat(6)), open = 1, gate, step))
            val asked = async { reader.fill(32_768) }
            runCurrent()
            assertTrue(asked.isCompleted, "FFmpeg waits for a fragment that is not written yet, $step bytes at a time")
            val head = asked.await()
            assertContentEquals(first, head.copyOf(first.size))
            gate.complete(Unit)
            val whole = head + reader.fill(1_000_000)
            assertEquals(listOf("styp", "moof", "mdat", "free", "moof", "mdat", "free"), boxes(whole).map { it.type })
        }
    }

    @Test
    fun aFragmentIsWrittenAgainAsSoonAsItIsWhole() = runTest {
        for (step in listOf(3, 100_000)) {
            val gate = CompletableDeferred<Unit>()
            val seen = mutableListOf<Int>()
            val reader = ArrivingFragments(Slow(listOf(moof + mdat(5), moof + mdat(6)), open = 1, gate, step), { bytes ->
                seen += bytes.size
                Mp4Bytes.box("moof", byteArrayOf(bytes.last()))
            })
            val asked = async { reader.fill(32_768) }
            runCurrent()
            assertTrue(asked.isCompleted)
            assertEquals(5, asked.await()[8].toInt())
            gate.complete(Unit)
            val whole = asked.await() + reader.fill(1_000_000)
            assertEquals(listOf("moof", "free", "moof", "free"), boxes(whole).map { it.type })
            assertEquals(listOf(moof.size + 108, moof.size + 108), seen)
        }
    }

    @Test
    fun whatIsNoSegmentPassesThroughAsItIs() = runTest {
        val open = CompletableDeferred(Unit)
        for (bytes in listOf("#EXTM3U\n#EXT-X-VERSION:7\n".encodeToByteArray(), Mp4Bytes.box("ftyp", ByteArray(12)) + mdat(1), byteArrayOf(1, 2, 3), ByteArray(0))) {
            assertContentEquals(bytes, ArrivingFragments(Slow(listOf(bytes), 1, open, 5)).fill(100_000))
        }
    }

    @Test
    fun aSegmentCutShortGivesWhatCame() = runTest {
        val open = CompletableDeferred(Unit)
        val cut = (moof + mdat(5)).copyOf(moof.size + 50)
        assertContentEquals(cut, ArrivingFragments(Slow(listOf(cut), 1, open, 9)).fill(100_000))
        // An empty mdat and a size that fills the rest of the file are boxes too.
        val odd = mdat(0, size = 0) + Mp4Bytes.u32(0) + "mdat".encodeToByteArray() + ByteArray(30)
        assertContentEquals(moof + odd, ArrivingFragments(Slow(listOf(moof + odd), 1, open, 9)).fill(100_000))
    }
}
