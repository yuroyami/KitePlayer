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
        // The old ones stay in front, so FFmpeg's place in the list does not jump.
        assertEquals((1005..1009).map { "a$it.ts" } + listOf("b2.ts", "b3.ts", "b4.ts"), segments(first))
        assertEquals(listOf("1005"), lines(first, "#EXT-X-MEDIA-SEQUENCE:"))
        assertEquals(listOf("0"), lines(first, "#EXT-X-DISCONTINUITY-SEQUENCE:"))
        assertTrue(first.indexOf("#EXT-X-DISCONTINUITY\n") in first.indexOf("a1009.ts") until first.indexOf("b2.ts"))
        val later = continuity.read(address, list(3, 5, name = "b"))
        assertEquals(listOf("1009") to "a1009.ts", lines(later, "#EXT-X-MEDIA-SEQUENCE:") to segments(later).first())
        val last = continuity.read(address, list(4, 5, name = "b"))
        assertEquals(listOf("1011") to "b3.ts", lines(last, "#EXT-X-MEDIA-SEQUENCE:") to segments(last).first())
        assertEquals(listOf("1"), lines(last, "#EXT-X-DISCONTINUITY-SEQUENCE:"))
        assertFalse("#EXT-X-DISCONTINUITY\n" in last, last)
        assertEquals(listOf(address), restarts)
        // And again.
        val again = continuity.read(address, list(0, 1, name = "c"))
        assertEquals("c0.ts" to 1011 + 7, segments(again).last() to lines(again, "#EXT-X-MEDIA-SEQUENCE:").single().toInt() + segments(again).size)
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
        assertEquals(listOf("5"), lines(served, "#EXT-X-MEDIA-SEQUENCE:"))
        assertEquals((5..9).map { "a$it.ts" } + listOf("a0.ts", "a1.ts", "a2.ts"), segments(served))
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
            assertEquals("c5.ts" to 109, segments(served).last() to lines(served, "#EXT-X-MEDIA-SEQUENCE:").single().toInt() + segments(served).size, where)
        }
        assertEquals(1, restarts.size)
    }

    /** A delivery network one segment behind, whose old segment was never listed here. */
    @Test
    fun aListFromBeforeTheOpenIsNoRestart() {
        val newest = continuity.read(address, list(100, 5))
        assertEquals(newest, continuity.read(address, list(99, 5)))
        assertEquals(list(101, 5), continuity.read(address, list(101, 5)))
        // The token in the query changes with each reload.
        fun signed(first: Int, token: Int) = list(first, 5).replace(".ts", ".ts?t=$token")
        val signedAt = "https://cdn.test/signed.m3u8"
        val before = continuity.read(signedAt, signed(100, 1))
        assertEquals(before, continuity.read(signedAt, signed(99, 2)))
        assertEquals(emptyList(), restarts)
    }

    @Test
    fun aVariantReadLongAfterTheRestartMovesToo() {
        val other = "https://cdn.test/low.m3u8"
        val unseen = "https://cdn.test/mid.m3u8"
        val _ = continuity.read(address, list(100, 5))
        val _ = continuity.read(other, list(100, 5))
        var newest = ""
        for (first in 0..200) newest = continuity.read(address, list(first, 5, name = "b"))
        fun end(text: String) = lines(text, "#EXT-X-MEDIA-SEQUENCE:").single().toInt() + segments(text).size
        for (where in listOf(other, unseen)) assertEquals(end(newest), end(continuity.read(where, list(200, 5, name = "c"))), where)
        assertEquals(1, restarts.size)
    }

    @Test
    fun anOldListReadFirstAfterTheRestartIsNotMoved() {
        val _ = continuity.read(address, list(100, 5))
        val _ = continuity.read(address, list(0, 3, name = "b"))
        val old = list(99, 5)
        assertEquals(old, continuity.read("https://cdn.test/low.m3u8", old))
    }

    @Test
    fun aClearMapStaysBeforeItsKey() {
        val head = "#EXT-X-MAP:URI=\"i.mp4\"\n"
        val _ = continuity.read(address, list(100, 5))
        val served = continuity.read(address, list(0, 3, name = "b", head = head, key = "#EXT-X-KEY:IV=0x01,METHOD=SAMPLE-AES,URI=\"k\"\n"))
        assertTrue(served.indexOf("#EXT-X-MAP") in 1 until served.indexOf("#EXT-X-KEY"), served)
        assertEquals(1, lines(served, "#EXT-X-KEY:").size, served)
    }

    @Test
    fun aNewListWithNoKeyIsClear() {
        val _ = continuity.read(address, list(100, 5, key = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n"))
        val served = continuity.read(address, list(0, 3, name = "b"))
        assertTrue("IV=0x" + 100.toString(16).padStart(32, '0') in served, served)
        assertTrue(served.indexOf("#EXT-X-KEY:METHOD=NONE") in 1 until served.indexOf("b0.ts"), served)
    }

    @Test
    fun theDateOfTheSegmentsLeftOutIsKept() {
        val _ = continuity.read(address, list(100, 5))
        val dated = list(0, 5, name = "b", key = "#EXT-X-DATERANGE:ID=\"ad\"\n#EXT-X-PROGRAM-DATE-TIME:2026-12-26T10:00:00Z\n")
        val served = continuity.read(address, dated)
        assertEquals(listOf("2026-12-26T10:00:04Z"), lines(served, "#EXT-X-PROGRAM-DATE-TIME:"))
        assertEquals(1, lines(served, "#EXT-X-DATERANGE:").size)
        assertTrue(served.indexOf("10:00:04Z") in 1 until served.indexOf("b2.ts"))
    }

    @Test
    fun aSegmentKeepsTheIvOfItsOwnNumber() {
        val key = "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n"
        val _ = continuity.read(address, list(100, 5, key = key))
        val served = continuity.read(address, list(0, 4, name = "b", key = key))
        assertEquals(listOf(1, 2, 3).map { "METHOD=AES-128,URI=\"k\",IV=0x" + "$it".padStart(32, '0') }, lines(served, "#EXT-X-KEY:").takeLast(3))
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

    private val sound = "https://cdn.test/sound.m3u8"

    private fun first(text: String) = lines(text, "#EXT-X-MEDIA-SEQUENCE:").single().toInt()

    /** The encoder wrote its last list of the sound a segment before or after that of the picture. */
    @Test
    fun aSoundThatEndedAtAnotherNumberGoesOnAfterItsOwnLast() {
        for (step in listOf(-1, 1)) {
            for (soundFirst in listOf(false, true)) {
                val continuity = HlsContinuity { now }.also { it.renditions = setOf(sound) }
                val _ = continuity.read(address, list(100, 5))
                val _ = continuity.read(sound, list(100 + step, 5, name = "s"))
                val case = "$step, sound first $soundFirst"
                val order = listOf(sound to "t", address to "b").let { if (soundFirst) it else it.reversed() }
                val served = order.associate { (where, name) -> where to continuity.read(where, list(0, 5, name = name)) }
                val old = (100 + step..104 + step).map { "s$it.ts" }
                assertEquals(old + listOf("t2.ts", "t3.ts", "t4.ts"), segments(served.getValue(sound)), case)
                assertEquals(100 + step, first(served.getValue(sound)), case)
                assertEquals((100..104).map { "a$it.ts" } + listOf("b2.ts", "b3.ts", "b4.ts"), segments(served.getValue(address)), case)
                for ((where, name) in order) {
                    val text = served.getValue(where)
                    assertEquals(listOf("0"), lines(text, "#EXT-X-DISCONTINUITY-SEQUENCE:"), case)
                    assertEquals(1, lines(text, "#EXT-X-DISCONTINUITY").count { it.isEmpty() }, case)
                    assertTrue(text.indexOf("#EXT-X-DISCONTINUITY\n") in 1 until text.indexOf("\n${name}2.ts"), case)
                }
                // The one that ended first lists what it lacks as part of its last segment.
                val (short, long) = if (step < 0) sound to address else address to sound
                assertEquals(1, lines(served.getValue(short), "#EXTINF:4.000000,").size, case)
                assertEquals(0, lines(served.getValue(long), "#EXTINF:4").size, case)
                // Both parts keep one number once the old segments left.
                for ((where, name) in order) {
                    var last = ""
                    for (n in 1..9) last = continuity.read(where, list(n, 5, name = name))
                    assertEquals(listOf("1"), lines(last, "#EXT-X-DISCONTINUITY-SEQUENCE:"), case)
                    assertEquals(105 + 9 - 2 + if (where == sound) step else 0, first(last), case)
                }
            }
        }
    }

    @Test
    fun aSoundWithNumbersOfItsOwnIsLeftAsItIs() {
        continuity.renditions = setOf(sound)
        val _ = continuity.read(address, list(100_000, 5))
        val _ = continuity.read(sound, list(700, 5, name = "s"))
        val _ = continuity.read(address, list(1_500, 5, name = "b"))
        for (n in listOf(701, 706, 712)) assertEquals(list(n, 5, name = "s"), continuity.read(sound, list(n, 5, name = "s")))
        // One that was never read before opens too.
        val unseen = "https://cdn.test/other.m3u8"
        continuity.renditions = setOf(sound, unseen)
        assertEquals(list(700, 5, name = "s").let(::segments), segments(continuity.read(unseen, list(700, 5, name = "s"))))
    }

    @Test
    fun aShorterSoundListWaitsForTheJoin() {
        continuity.renditions = setOf(sound)
        val _ = continuity.read(address, list(100, 5))
        val before = continuity.read(sound, list(100, 5, name = "s"))
        val _ = continuity.read(address, list(0, 5, name = "b"))
        assertEquals(before, continuity.read(sound, list(0, 2, name = "t")))
        val served = continuity.read(sound, list(0, 4, name = "t"))
        assertEquals(listOf("t2.ts", "t3.ts"), segments(served).takeLast(2))
        assertEquals(100, first(served))
    }

    @Test
    fun aVariantReadAsTheNewNumbersPassTheOldMovesToo() {
        val _ = continuity.read(address, list(100, 5))
        var newest = ""
        for (n in 0..99) {
            newest = continuity.read(address, list(n, 5, name = "b"))
            now += 2_000_000
        }
        val other = continuity.read("https://cdn.test/low.m3u8", list(100, 5, name = "c"))
        assertEquals(first(newest) + segments(newest).size + 1, first(other) + segments(other).size)
    }

    /** The numbers of a sound and its picture can be far apart after days. None of them may fall. */
    @Test
    fun aSoundFarFromItsPictureGoesOnAfterItsOwnLastToo() {
        for (own in listOf(0, 60, 90, 96, 110, 540)) {
            for (soundFirst in listOf(false, true)) {
                val continuity = HlsContinuity { now }.also { it.renditions = setOf(sound) }
                val _ = continuity.read(address, list(100, 5))
                val _ = continuity.read(sound, list(own + 20, 5, name = "s"))
                val case = "$own, sound first $soundFirst"
                val order = listOf(sound to "t", address to "b").let { if (soundFirst) it else it.reversed() }
                val served = order.associate { (where, name) -> where to continuity.read(where, list(0, 5, name = name)) }
                assertEquals((own + 20..own + 24).map { "s$it.ts" } + listOf("t2.ts", "t3.ts", "t4.ts"), segments(served.getValue(sound)), case)
                assertEquals(own + 20, first(served.getValue(sound)), case)
                assertEquals((100..104).map { "a$it.ts" } + listOf("b2.ts", "b3.ts", "b4.ts"), segments(served.getValue(address)), case)
                assertEquals(100, first(served.getValue(address)), case)
            }
        }
    }

    /** Only the sound started again. A quality read for the first time then is a part of the stream that runs on. */
    @Test
    fun aSoundThatStartsAgainAloneMovesNoPicture() {
        val other = "https://cdn.test/low.m3u8"
        continuity.renditions = setOf(sound)
        val _ = continuity.read(address, list(100, 5))
        val _ = continuity.read(sound, list(540, 5, name = "s"))
        val _ = continuity.read(sound, list(0, 5, name = "t"))
        for (n in 101..111) assertEquals(list(n, 5), continuity.read(address, list(n, 5)))
        assertEquals(list(111, 5, name = "c"), continuity.read(other, list(111, 5, name = "c")))
        // And after a pause longer than its list.
        now += 50_000_000
        assertEquals(list(131, 5), continuity.read(address, list(131, 5)))
        // One that does start again then moves.
        assertEquals("d4.ts", segments(continuity.read(address, list(0, 5, name = "d"))).last())
        assertTrue("#EXT-X-DISCONTINUITY\n" in continuity.read(address, list(1, 5, name = "d")))
    }

    @Test
    fun aListThatNeverStartedAgainIsNotMovedLongAfterAnotherDid() {
        val other = "https://cdn.test/low.m3u8"
        continuity.renditions = setOf(sound)
        val _ = continuity.read(address, list(100, 5))
        val _ = continuity.read(sound, list(5_000, 5, name = "s"))
        for (n in 0..50) {
            val _ = continuity.read(address, list(n, 5, name = "b"))
            now += 2_000_000
        }
        assertEquals(list(5_051, 5, name = "s"), continuity.read(sound, list(5_051, 5, name = "s")))
        assertEquals(list(151, 5, name = "c"), continuity.read(other, list(151, 5, name = "c")))
    }

    @Test
    fun aShorterListTakesTheRealLengthOfWhatItLacks() {
        continuity.renditions = setOf(sound)
        val _ = continuity.read(address, list(100, 5).replace("2.0,\na104", "0.3,\na104"))
        val _ = continuity.read(sound, list(100, 6, name = "s"))
        val served = continuity.read(address, list(0, 5, name = "b"))
        assertEquals(1, lines(served, "#EXTINF:2.300000,").size, served)
    }
}
