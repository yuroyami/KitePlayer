package io.github.yuroyami.kiteplayer.ffmpeg

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/** The order of the outer boxes of an MP4 file, which says whether a source that cannot seek can play it (#1889). */
class BoxOrderTest {

    @Test
    fun largeMediaBeforeTheIndexIsFound() {
        assertEquals(BoxOrder.Verdict.MediaFirst, verdictOf(box("ftyp", 32), box("free", 8), header("mdat", 1_000_000)))
    }

    @Test
    fun aMediaBoxWithALongSizeIsFoundToo() {
        val long = ByteArray(16).also {
            it[3] = 1
            "mdat".encodeToByteArray().copyInto(it, 4)
            it[11] = 1
        }
        assertEquals(BoxOrder.Verdict.MediaFirst, verdictOf(box("ftyp", 32), long))
    }

    @Test
    fun anIndexBeforeTheMediaIsFine() {
        assertEquals(BoxOrder.Verdict.Fine, verdictOf(box("ftyp", 32), box("moov", 500), header("mdat", 1_000_000)))
        assertEquals(BoxOrder.Verdict.Fine, verdictOf(box("ftyp", 32), box("moof", 500), header("mdat", 1_000_000)))
    }

    @Test
    fun mediaThatFitsTheBufferIsNoReasonToRefuse() {
        assertEquals(BoxOrder.Verdict.Fine, verdictOf(box("ftyp", 32), box("mdat", 2_000), box("moov", 500)))
    }

    @Test
    fun otherFilesAreFine() {
        assertEquals(BoxOrder.Verdict.Fine, verdictOf("RIFF1234WAVEfmt ".encodeToByteArray()))
        assertEquals(BoxOrder.Verdict.Fine, verdictOf("#EXTM3U\n#EXTINF:4".encodeToByteArray()))
    }

    /** The verdict on [parts] in one read, which has to be that of one byte for each read. */
    private fun verdictOf(vararg parts: ByteArray): BoxOrder.Verdict {
        val bytes = ByteArrayOutputStream().also { out -> parts.forEach(out::write) }.toByteArray()
        val whole = BoxOrder().read(bytes, 0, bytes.size)
        val order = BoxOrder()
        var slow = BoxOrder.Verdict.Unknown
        for (at in bytes.indices) if (slow == BoxOrder.Verdict.Unknown) slow = order.read(bytes, at, 1)
        assertEquals(whole, slow, "the size of the reads must not matter")
        return whole
    }

    private fun header(type: String, size: Int): ByteArray =
        byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(), (size shr 8).toByte(), size.toByte()) + type.encodeToByteArray()

    private fun box(type: String, size: Int): ByteArray = header(type, size) + ByteArray(size - 8)
}
