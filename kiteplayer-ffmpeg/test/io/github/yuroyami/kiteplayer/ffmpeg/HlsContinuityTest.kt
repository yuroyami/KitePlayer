package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A live playlist that its encoder starts again from a lower number (#1890). */
class HlsContinuityTest {

    private val address = "https://cdn.test/live.m3u8"
    private var now = 0L
    private val restarts = mutableListOf<String>()
    private val continuity = HlsContinuity { now }.also { it.onRestart = { address -> restarts += address } }

    private fun list(first: Int, count: Int, name: String = "a", head: String = "", key: String = "") = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n$head$key")
        for (n in first until first + count) append("#EXTINF:2.0,\n$name$n.ts\n")
    }

    private fun lines(text: String, tag: String) = text.lines().filter { it.startsWith(tag) }.map { it.removePrefix(tag) }

    private fun segments(text: String) = text.lines().filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun aListThatOnlyRisesIsServedAsItIs() {
        for (first in 1000..1010) {
            val sent = list(first, 5)
            assertEquals(sent, continuity.read(address, sent))
        }
        assertEquals(emptyList(), restarts)
    }

    @Test
    fun aNewListGoesOnAfterTheOldOne() {
        val _ = continuity.read(address, list(1005, 5))
        val first = continuity.read(address, list(0, 5, name = "b"))
        assertEquals(listOf("b2.ts", "b3.ts", "b4.ts"), segments(first))
        assertEquals(listOf("1010"), lines(first, "#EXT-X-MEDIA-SEQUENCE:"))
        assertEquals(listOf("0"), lines(first, "#EXT-X-DISCONTINUITY-SEQUENCE:"))
        assertTrue(first.indexOf("#EXT-X-DISCONTINUITY\n") in 1 until first.indexOf("b2.ts"))
        val later = continuity.read(address, list(3, 5, name = "b"))
        assertEquals(listOf("1011"), lines(later, "#EXT-X-MEDIA-SEQUENCE:"))
        assertEquals(listOf("1"), lines(later, "#EXT-X-DISCONTINUITY-SEQUENCE:"))
        assertFalse("#EXT-X-DISCONTINUITY\n" in later, later)
        assertEquals(listOf(address), restarts)
        // And again.
        val again = continuity.read(address, list(0, 1, name = "c"))
        assertEquals(listOf("1016") to listOf("c0.ts"), lines(again, "#EXT-X-MEDIA-SEQUENCE:") to segments(again))
        assertEquals(2, restarts.size)
    }

    @Test
    fun anOldListForOneReloadIsNoRestart() {
        val _ = continuity.read(address, list(10, 5))
        val newest = continuity.read(address, list(11, 5))
        assertEquals(newest, continuity.read(address, list(10, 5)))
        now += 1_000_000
        assertEquals(list(12, 5), continuity.read(address, list(12, 5)))
        now += 60_000_000
        assertEquals(list(12, 5), continuity.read(address, list(11, 5)))
        assertEquals(emptyList(), restarts)
    }

    @Test
    fun aListThatStaysBehindUnderTheSameNamesIsOne() {
        for (first in 0..5) {
            val _ = continuity.read(address, list(first, 5))
        }
        assertEquals(list(5, 5), continuity.read(address, list(0, 2)))
        now += 2_000_000
        val served = continuity.read(address, list(0, 3))
        assertEquals(listOf("10"), lines(served, "#EXT-X-MEDIA-SEQUENCE:"))
        assertEquals(1, restarts.size)
    }

    @Test
    fun theOtherVariantsMoveByTheSameStep() {
        val other = "https://cdn.test/low.m3u8"
        val unseen = "https://cdn.test/sound.m3u8"
        val _ = continuity.read(address, list(100, 5))
        val _ = continuity.read(other, list(99, 5))
        val _ = continuity.read(address, list(0, 5, name = "b"))
        for (where in listOf(other, unseen)) {
            val served = continuity.read(where, list(0, 6, name = "c"))
            assertEquals("105" to "c2.ts", lines(served, "#EXT-X-MEDIA-SEQUENCE:").single() to segments(served).first(), where)
        }
        assertEquals(1, restarts.size)
    }

    @Test
    fun aSegmentKeepsTheIvOfItsOwnNumber() {
        val key = "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n"
        val _ = continuity.read(address, list(100, 5, key = key))
        val served = continuity.read(address, list(0, 4, name = "b", key = key))
        assertEquals(listOf(1, 2, 3).map { "METHOD=AES-128,URI=\"k\",IV=0x" + "$it".padStart(32, '0') }, lines(served, "#EXT-X-KEY:"))
    }

    @Test
    fun anEmptyListWhileTheEncoderStartsIsTheOneBefore() {
        val before = continuity.read(address, list(100, 5))
        assertEquals(before, continuity.read(address, list(0, 0)))
    }

    @Test
    fun aLowLatencyListIsLeftAlone() {
        val head = "#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES\n"
        val _ = continuity.read(address, list(100, 5, head = head))
        assertEquals(list(0, 5, head = head), continuity.read(address, list(0, 5, head = head)))
    }
}
