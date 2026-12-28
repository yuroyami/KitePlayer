package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the backend says about the chip of this machine (#1695). */
class DecodesInHardwareTest {
    @Test
    fun aNameThatIsNoPictureHasNoAnswer(): Unit = runBlocking {
        assertNull(decodesInHardware("mp4a.40.2", 1920, 1080))
        assertNull(decodesInHardware("theora", 1920, 1080))
    }

    /** VideoToolbox, Direct3D and the Linux drivers have no VVC route here, so this needs no driver to be true. */
    @Test
    fun aCodecWithNoRouteIsNotInHardware(): Unit = runBlocking {
        assertEquals(false, decodesInHardware("vvc1.1.L123.CQA", 1920, 1080))
    }

    @Test
    fun theAnswerIsKeptAndComesFast(): Unit = runBlocking {
        val codecs = listOf("avc1.640028", "hvc1.2.4.L120.B0", "av01.0.08M.10", "vp09.02.41.10")
        val first = codecs.map { decodesInHardware(it, 3840, 2160) }
        val from = System.nanoTime()
        repeat(1000) { assertEquals(first, codecs.map { decodesInHardware(it, 3840, 2160) }) }
        check(System.nanoTime() - from < 2_000_000_000L) { "4000 answers took ${(System.nanoTime() - from) / 1_000_000} ms" }
    }
}
