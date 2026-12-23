package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A blocking low-latency playlist as FFmpeg is given it: a segment for each part (#458). */
class HlsLowLatencyPlaylistTest {

    /**
     * A playlist of segments 10 to 13, two seconds each in six parts of a third of a second,
     * listing the parts of the segments from [partsFrom] on, and [tail] parts of segment 14,
     * which is still being made.
     */
    private fun playlist(first: Long = 10, last: Long = 13, partsFrom: Long = 12, tail: Int = 1, ended: Boolean = false, hint: String? = null) = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:9")
        appendLine("#EXT-X-TARGETDURATION:2")
        appendLine("#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=1.0")
        appendLine("#EXT-X-PART-INF:PART-TARGET=0.33334")
        appendLine("#EXT-X-MEDIA-SEQUENCE:$first")
        appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
        for (segment in first..last) {
            appendLine("#EXT-X-PROGRAM-DATE-TIME:2026-12-11T10:00:${(segment * 2).toString().padStart(2, '0')}.000Z")
            if (segment >= partsFrom) {
                for (part in 0 until 6) appendLine("#EXT-X-PART:DURATION=0.33334,URI=\"p$segment.$part.m4s\"${if (part == 0) ",INDEPENDENT=YES" else ""}")
            }
            appendLine("#EXTINF:2.0,")
            appendLine("s$segment.m4s")
        }
        if (!ended) {
            for (part in 0 until tail) appendLine("#EXT-X-PART:DURATION=0.33334,URI=\"p${last + 1}.$part.m4s\"${if (part == 0) ",INDEPENDENT=YES" else ""}")
            appendLine("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"${hint ?: "p${last + 1}.$tail.m4s"}\"")
        } else {
            appendLine("#EXT-X-ENDLIST")
        }
    }

    private fun served(text: String): List<String> = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun tag(text: String, name: String): String? = text.lines().firstOrNull { it.startsWith("#$name:") }?.substringAfter(':')

    @Test
    fun aPlaylistWithoutPartsOrBlockingReloadIsNotRead() {
        val reader = HlsLowLatencyPlaylist()
        assertNull(reader.read("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\ns0.ts\n", BASE))
        val noBlocking = playlist().replace("CAN-BLOCK-RELOAD=YES,", "")
        assertNull(HlsLowLatencyPlaylist().read(noBlocking, BASE))
        assertNull(reader.reload)
        assertNull(reader.hint)
    }

    @Test
    fun eachPartIsASegmentAndOlderSegmentsStayWhole() {
        val reader = HlsLowLatencyPlaylist()
        val text = reader.read(playlist(), BASE)!!
        assertEquals(
            listOf("s10.m4s", "s11.m4s") + (12..13L).flatMap { s -> (0 until 6).map { "p$s.$it.m4s" } } + "p14.0.m4s",
            served(text).map { it.removePrefix(BASE) },
        )
        assertTrue(served(text).all { it.startsWith(BASE) }, "every address is absolute")
        assertFalse("EXT-X-PART" in text || "PRELOAD-HINT" in text || "SERVER-CONTROL" in text, text)
        assertEquals("1", tag(text, "EXT-X-TARGETDURATION"))
        assertEquals("0", tag(text, "EXT-X-MEDIA-SEQUENCE"))
        // Just inside the third part from the end, so FFmpeg starts at that part and not one early.
        assertEquals("TIME-OFFSET=-0.99952", tag(text, "EXT-X-START"))
        assertEquals("URI=\"${BASE}init.mp4\"", tag(text, "EXT-X-MAP"))
        assertEquals(4, text.lines().count { it.startsWith("#EXT-X-PROGRAM-DATE-TIME:") }, "one date for each segment, before its first part")
        assertEquals("_HLS_msn=14&_HLS_part=1", reader.reload)
        assertEquals("${BASE}p14.1.m4s", reader.hint)
    }

    /** A segment that comes back whole after a pause goes on after the parts that were seen (#1196). */
    @Test
    fun aSegmentWhosePartsWereMissedKeepsItsWholeLength() {
        fun head(key: String) = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES\n" +
            "#EXT-X-PART-INF:PART-TARGET=1.0\n#EXT-X-MEDIA-SEQUENCE:10\n$key"
        fun whole(segment: Int) = "#EXTINF:4.0,\ns$segment.m4s\n"
        fun part(segment: Int, part: Int) = "#EXT-X-PART:DURATION=1.0,URI=\"p$segment.$part.m4s\"\n"
        fun seconds(text: String): List<Double> = text.lines().filter { it.startsWith("#EXTINF:") }.map { it.substringAfter(':').substringBefore(',').toDouble() }

        val reader = HlsLowLatencyPlaylist()
        reader.read(head("") + whole(10) + part(11, 0) + part(11, 1), BASE)
        repeat(2) {
            val later = reader.read(head("") + (10..16).joinToString("") { whole(it) } + part(17, 0), BASE)!!
            assertEquals(listOf(4.0, 1.0, 1.0, 2.0, 4.0, 4.0, 4.0, 4.0, 4.0, 1.0), seconds(later))
            val rest = reader.rest(served(later)[3])!!
            assertEquals("${BASE}s11.m4s", rest.segment)
            assertEquals(listOf("${BASE}p11.0.m4s", "${BASE}p11.1.m4s"), rest.parts.map { it.first })
            assertFalse("EXT-X-DISCONTINUITY" in later)
        }

        // A segment encrypted as one cannot be read from its middle, so the jump is marked.
        val key = "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n"
        val locked = HlsLowLatencyPlaylist()
        locked.read(head(key) + whole(10) + part(11, 0), BASE)
        repeat(2) {
            val later = locked.read(head(key) + (10..13).joinToString("") { whole(it) }, BASE)!!.lines()
            assertEquals(1, later.count { it == "#EXT-X-DISCONTINUITY" })
            assertEquals("${BASE}s12.m4s", later[later.indexOf("#EXT-X-DISCONTINUITY") + 2])
        }
    }

    @Test
    fun aPartKeepsItsNumberAcrossReloads() {
        val reader = HlsLowLatencyPlaylist()
        val first = reader.read(playlist(), BASE)!!
        // Two parts later the window lost segment 10, and segment 11's parts were never listed.
        val second = reader.read(playlist(first = 11, tail = 3), BASE)!!
        fun numbered(text: String): Map<String, Long> {
            val start = tag(text, "EXT-X-MEDIA-SEQUENCE")!!.toLong()
            return served(text).withIndex().associate { (index, address) -> address.removePrefix(BASE) to start + index }
        }
        val before = numbered(first)
        val after = numbered(second)
        for ((address, number) in before) if (address in after) assertEquals(number, after[address], address)
        assertEquals(1L, after["s11.m4s"])
        assertEquals(before.getValue("p14.0.m4s") + 2, after["p14.2.m4s"])
        assertEquals("_HLS_msn=14&_HLS_part=3", reader.reload)
    }

    @Test
    fun aSegmentFirstReadInPartsStaysInPartsOnceComplete() {
        val reader = HlsLowLatencyPlaylist()
        reader.read(playlist(), BASE)
        // Segment 14 is complete, and the server no longer lists the parts of 12 and 13.
        val text = reader.read(playlist(first = 12, last = 14, partsFrom = 14, tail = 0), BASE)!!
        val addresses = served(text).map { it.removePrefix(BASE) }
        assertEquals((12..14L).flatMap { s -> (0 until 6).map { "p$s.$it.m4s" } }, addresses)
        assertEquals("_HLS_msn=15&_HLS_part=0", reader.reload)
    }

    @Test
    fun anEndedPlaylistEndsAndAsksForNoReload() {
        val reader = HlsLowLatencyPlaylist()
        reader.read(playlist(), BASE)
        val text = reader.read(playlist(last = 14, ended = true), BASE)!!
        assertTrue("#EXT-X-ENDLIST" in text)
        assertNull(tag(text, "EXT-X-START"))
        assertNull(reader.reload)
        assertNull(reader.hint)
    }

    @Test
    fun bytesOfOneFileKeepTheirRanges() {
        val text = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES")
            appendLine("#EXT-X-PART-INF:PART-TARGET=0.5")
            appendLine("#EXT-X-MEDIA-SEQUENCE:3")
            appendLine("#EXT-X-PART:DURATION=0.5,URI=\"s3.mp4\",BYTERANGE=1000@0")
            appendLine("#EXT-X-PART:DURATION=0.5,URI=\"s3.mp4\",BYTERANGE=800")
            appendLine("#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"s3.mp4\",BYTERANGE-START=1800")
        }
        val reader = HlsLowLatencyPlaylist()
        val served = reader.read(text, BASE)!!
        assertEquals(listOf("1000@0", "800@1000"), served.lines().filter { it.startsWith("#EXT-X-BYTERANGE:") }.map { it.substringAfter(':') })
        assertEquals("TIME-OFFSET=-1.5", tag(served, "EXT-X-START"), "three part targets without PART-HOLD-BACK")
        assertNull(reader.hint, "a hinted byte range is read when FFmpeg asks for it")
        assertEquals("_HLS_msn=3&_HLS_part=2", reader.reload)
    }

    private companion object {
        const val BASE = "https://live.test/ll/"
    }
}
