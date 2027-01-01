package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.DashEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The `emsg` boxes of a media segment, read as its bytes pass (#702). */
class EmsgTest {

    private fun u32(value: Long) = byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
    private fun u64(value: Long) = u32(value ushr 32) + u32(value and 0xFFFF_FFFFL)
    private fun text(value: String) = value.encodeToByteArray() + 0
    private fun box(type: String, body: ByteArray) = u32(8L + body.size) + type.encodeToByteArray() + body

    /** A segment of a track at 1000 ticks a second whose media time starts at 10 s. */
    private val segment: ByteArray =
        box("styp", "msdh".encodeToByteArray() + u32(0)) +
            // Version 1, before the moof that places it: a quarter second into the segment.
            box("emsg", u32(1L shl 24) + u32(1000) + u64(10_250) + u32(500) + u32(9) + text("urn:a") + text("x") + byteArrayOf(1, 2)) +
            box("emsg", u32(0) + text("urn:b") + text("") + u32(1000) + u32(0) + u32(0) + u32(1)) +
            box("emsg", u32(0) + text("urn:a") + text("y") + u32(90_000) + u32(45_000) + u32(0xFFFF_FFFFL) + u32(7)) +
            box("moof", box("mfhd", u32(0) + u32(1)) + box("traf", box("tfhd", u32(0) + u32(1)) + box("tfdt", u32(1L shl 24) + u64(10_000)))) +
            box("mdat", ByteArray(100))

    private fun read(chunk: Int): List<Pair<Long, DashEvent>> {
        val found = mutableListOf<Pair<Long, DashEvent>>()
        val scanner = EmsgScanner(setOf("urn:a"), startMicros = 20_000_000) { at, event -> found += at to event }
        var at = 0
        while (at < segment.size) {
            val count = minOf(chunk, segment.size - at)
            scanner.feed(segment, at, count)
            at += count
        }
        return found
    }

    @Test
    fun eachBoxOfADeclaredSchemeIsPlacedFromTheSegmentsStart() {
        for (chunk in listOf(1, 7, segment.size)) {
            val found = read(chunk)
            assertEquals(listOf(20_500_000L to "7", 20_250_000L to "9"), found.map { it.first to it.second.id }, "in chunks of $chunk")
            val (zero, one) = found.map { it.second }
            assertEquals("y", zero.value)
            assertEquals(null, zero.duration)
            assertEquals(500L, one.duration?.inWholeMilliseconds)
            assertTrue(one.messageData.contentEquals(byteArrayOf(1, 2)))
            assertTrue(one.inband)
        }
    }

    /** A box may count in a timescale of its own, beside a track that counts in another (#1302). */
    @Test
    fun aBoxWithItsOwnTimescaleIsPlacedByTheTracks() {
        val event = box("emsg", u32(1L shl 24) + u32(1000) + u64(10_250) + u32(500) + u32(9) + text("urn:a") + text("x"))
        val fragment = box("moof", box("traf", box("tfdt", u32(1L shl 24) + u64(900_000))))
        for (segment in listOf(event + fragment, fragment + event)) {
            val found = mutableListOf<Long>()
            val scanner = EmsgScanner(setOf("urn:a"), startMicros = 20_000_000, trackTimescale = 90_000) { at, _ -> found += at }
            scanner.feed(segment, 0, segment.size)
            assertEquals(listOf(20_250_000L), found)
        }
    }

    @Test
    fun bytesThatAreNoBoxesGiveNothing() {
        val found = mutableListOf<Pair<Long, DashEvent>>()
        val scanner = EmsgScanner(setOf("urn:a"), 0) { at, event -> found += at to event }
        val ts = ByteArray(376) { if (it % 188 == 0) 0x47 else 0x10 }
        scanner.feed(ts, 0, ts.size)
        assertEquals(emptyList(), found)
    }

    @Test
    fun theSchemesASetDeclaresAreRead() {
        val manifest = DashManifestParser.parse(
            """<MPD type="static" mediaPresentationDuration="PT4S"><Period>
                <AdaptationSet contentType="video" mimeType="video/mp4"><InbandEventStream schemeIdUri="urn:a" value="1"/>
                  <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>
                  <Representation id="v" bandwidth="1"><InbandEventStream schemeIdUri="urn:b"/></Representation>
                </AdaptationSet></Period></MPD>""",
            "https://cdn.test/vod/movie.mpd",
            DashUrlPolicy.Default,
        )
        assertEquals(listOf("urn:a", "urn:b"), manifest.periods.single().adaptationSets.single().inbandEventSchemes)
    }

    @Test
    fun boxesThatNoFragmentPlacesAreKeptToALimit() {
        var bytes = 0L
        val scanner = EmsgScanner(setOf("urn:a"), startMicros = 0) { _, event -> bytes += event.messageData.size }
        val event = box("emsg", u32(1L shl 24) + u32(1000) + u64(10_250) + u32(500) + u32(9) + text("urn:a") + text("x") + ByteArray(1_000_000))
        repeat(20) { scanner.feed(event, 0, event.size) }
        val moof = box("moof", box("traf", box("tfdt", u32(1L shl 24) + u64(10_000))))
        scanner.feed(moof, 0, moof.size)
        assertEquals(4_000_000L, bytes)
    }

    private fun event(bytes: Int = 0) =
        DashEvent(kotlin.time.Duration.ZERO, null, "urn:a", null, null, ByteArray(bytes), inband = false)

    @Test
    fun manyEventsAgainstManySegmentsAreWrittenInOnePass() {
        val segments = List(20_000) { DashTimedSegment("https://cdn.test/$it.m4s", null, it + 1L, it * 1_000_000L, 1_000_000L) }
        val events = List(40_000) { 1_000_000_000_000L + it to event() }
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        DashHls.mediaPlaylist(DashTimedPlan(null, null, segments), live = false, events = events)
        val took = started.elapsedNow()
        assertTrue(took.inWholeSeconds < 5, "the playlist took $took")
    }

    @Test
    fun anEventIsWrittenOnceAndAllOfThemToALimit() {
        fun tags(segments: List<DashTimedSegment>, events: List<Pair<Long, DashEvent>>) =
            DashHls.mediaPlaylist(DashTimedPlan(null, null, segments), live = false, events = events).lines()
                .filter { it.startsWith(io.github.yuroyami.kiteplayer.network.STAND_IN_EVENT_TAG) }
        val overlapping = List(1_000) { DashTimedSegment("https://cdn.test/$it.m4s", null, it + 1L, 0L, 1_000_000L) }
        assertEquals(1, tags(overlapping, listOf(500_000L to event())).size)
        val row = List(10) { DashTimedSegment("https://cdn.test/$it.m4s", null, it + 1L, it * 1_000_000L, 1_000_000L) }
        assertEquals(3, tags(row, listOf(8_500_000L to event(), 500_000L to event(), 500_001L to event())).size, "events out of order")
        val large = tags(row, List(1_000) { it * 1_000L to event(100_000) }).sumOf { it.length }
        assertTrue(large < 10_000_000, "the events take $large characters")
    }

    @Test
    fun aTimelineThatGoesBackIsRefusedAndASmallOverlapIsNot() {
        fun manifest(entries: String) = DashManifestParser.parse(
            """<MPD type="static" mediaPresentationDuration="PT600S"><Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <SegmentTemplate media="v-${'$'}Time${'$'}.m4s" timescale="1000"><SegmentTimeline>$entries</SegmentTimeline></SegmentTemplate>
                  <Representation id="v" bandwidth="1"/></AdaptationSet></Period></MPD>""",
            "https://cdn.test/a.mpd", DashUrlPolicy.Default,
        )
        fun plan(entries: String) = manifest(entries).let { mpd ->
            val period = mpd.periods.single()
            DashManifestParser.timedPlan(mpd, period, period.adaptationSets.single().representations.single(), DashUrlPolicy.Default, null)!!
        }
        assertEquals(3, plan("""<S t="0" d="1000"/><S t="990" d="1000"/><S t="1990" d="1000"/>""").segments.size)
        kotlin.test.assertFailsWith<IllegalArgumentException> { plan("""<S t="0" d="1000"/>""".repeat(500)) }
    }
}
