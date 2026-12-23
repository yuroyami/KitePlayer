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
}
