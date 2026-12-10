package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PeriodStart
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Sample
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** A manifest of several Periods played as one presentation (#403). */
class DashPeriodsTest {

    private fun parse(xml: String) = DashManifestParser.parse(xml, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default)

    private fun set(kind: String, id: String? = null, lang: String? = null, bandwidths: List<Int> = listOf(500_000)) =
        """<AdaptationSet contentType="$kind" mimeType="$kind/mp4"${id?.let { " id=\"$it\"" } ?: ""}${lang?.let { " lang=\"$it\"" } ?: ""}>""" +
            """<SegmentTemplate media="${kind}-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>""" +
            bandwidths.joinToString("") { """<Representation id="r$it" bandwidth="$it"/>""" } + "</AdaptationSet>"

    @Test
    fun aPeriodWithoutAStartOrALengthTakesThemFromItsNeighbours() {
        val manifest = parse(
            """<MPD type="static" mediaPresentationDuration="PT60S">
                <Period start="PT0S">${set("video")}</Period>
                <Period start="PT30S" duration="PT10S">${set("video")}</Period>
                <Period>${set("video")}</Period>
            </MPD>""",
        )
        val timings = manifest.periodTimings()
        assertEquals(listOf(0L, 30_000_000L, 40_000_000L), timings.map { it.startMicros })
        assertEquals(listOf(30_000_000L, 10_000_000L, 20_000_000L), timings.map { it.durationMicros })
    }

    private val withAnAdSlot =
        """<MPD type="static" mediaPresentationDuration="PT20S" xmlns:xlink="http://www.w3.org/1999/xlink">
            <Period start="PT0S" duration="PT5S">${set("video")}</Period>
            <Period start="PT5S" duration="PT3S" xlink:href="https://ads.test/slot.xml" xlink:actuate="onLoad"/>
            <Period>${set("video")}</Period>
        </MPD>"""

    /**
     * A Period with no picture and no sound, an ad slot that is only an xlink reference, is left out
     * rather than refusing the whole presentation, and the Periods after it keep their place (#751).
     */
    @Test
    fun aPeriodWithNoMediaIsLeftOutAndTheOthersKeepTheirPlace() {
        val manifest = parse(withAnAdSlot)
        val kept = manifest.withoutEmptyPeriods()
        assertEquals(2, kept.periods.size, "the empty Period is left out")
        assertEquals(listOf(0L, 8_000_000L), kept.periodTimings().map { it.startMicros }, "the last Period moved")
    }

    /** The presentation with that Period plays: it was refused for Periods "in a container the HLS path does not take" (#751). */
    @Test
    fun aPresentationWithAnEmptyPeriodIsNotRefused() {
        DashDoor.route("https://cdn.test/vod/movie.mpd", parse(withAnAdSlot), DashUrlPolicy.Default, Long.MAX_VALUE)
    }

    @Test
    fun aPeriodThatFollowsOneOfUnknownLengthNeedsItsOwnStart() {
        val manifest = parse(
            """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">
                <Period start="PT0S">${set("video")}</Period>
                <Period>${set("video")}</Period>
            </MPD>""",
        )
        assertFailsWith<DashUnsupportedException> { manifest.periodTimings() }
    }

    @Test
    fun aTrackFindsItsSetByIdThenByPlaceThenByLanguage() {
        val manifest = parse(
            """<MPD type="static" mediaPresentationDuration="PT30S">
                <Period duration="PT10S">${set("video", id = "v")}${set("audio", id = "en", lang = "en")}${set("audio", id = "de", lang = "de")}</Period>
                <Period duration="PT10S">${set("audio", id = "de", lang = "de")}${set("video", id = "v")}${set("audio", id = "en", lang = "en")}</Period>
                <Period duration="PT10S">${set("audio", lang = "fr")}${set("audio", lang = "de")}${set("video", bandwidths = listOf(200_000, 450_000, 2_000_000))}</Period>
            </MPD>""",
        )
        val (first, second, third) = manifest.periods
        val tracks = DashHls.presentation(first).tracks
        val german = tracks.single { it.set.lang == "de" }
        val video = tracks.single { it.role == DashHlsRole.Video }
        assertEquals(0 to 0, DashPeriods.match(german, first, second), "the same id")
        assertEquals(1 to 0, DashPeriods.match(video, first, second), "the same id")
        assertEquals(1 to 0, DashPeriods.match(german, first, third), "the same place among as many sets of its kind")
        assertEquals(2 to 1, DashPeriods.match(video, first, third), "the representation of the nearest bandwidth")
        val pictureOnly = parse("""<MPD type="static" mediaPresentationDuration="PT9S"><Period>${set("video")}</Period></MPD>""").periods.single()
        assertNull(DashPeriods.match(german, first, pictureOnly), "a Period with no sound gives the sound track nothing")
    }

    /** A five second main Period, then a four second one in another timescale, track and configuration, whose media time starts at 90 s. */
    private val joined = parse(JOINED_XML)

    private companion object {
        val JOINED_XML = """
        <MPD type="static" mediaPresentationDuration="PT9S">
            <Period id="main" start="PT0S" duration="PT5S">
                <AdaptationSet id="1" contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="a-${'$'}Number${'$'}.m4s" initialization="a-init.mp4" timescale="1000" duration="2000"/>
                    <Representation id="v" bandwidth="500000"/>
                </AdaptationSet>
                <AdaptationSet id="2" contentType="text" mimeType="text/vtt" lang="de">
                    <Representation id="de" bandwidth="1000"><BaseURL>a.vtt</BaseURL></Representation>
                </AdaptationSet>
            </Period>
            <Period id="ad" duration="PT4S">
                <AdaptationSet id="1" contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="b-${'$'}Number${'$'}.m4s" initialization="b-init.mp4" timescale="90000" duration="180000"
                                     startNumber="45" presentationTimeOffset="8100000"/>
                    <Representation id="v" bandwidth="400000"/>
                </AdaptationSet>
                <AdaptationSet id="2" contentType="text" mimeType="text/vtt" lang="de">
                    <Representation id="de" bandwidth="1000"><BaseURL>b.vtt</BaseURL></Representation>
                </AdaptationSet>
            </Period>
        </MPD>
        """.trimIndent()
    }

    private val avcA = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1), pps = byteArrayOf(0x68, 1))
    private val avcB = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 2), pps = byteArrayOf(0x68, 2))

    private val files = mapOf(
        "a-init.mp4" to Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avcA),
        "a-1.m4s" to Mp4Bytes.segment(1, 0, listOf(Sample(1000, byteArrayOf(1), 0), Sample(1000, byteArrayOf(2), Fmp4.NON_SYNC))),
        "b-init.mp4" to Mp4Bytes.init(2, 90_000, "vide", "avc1", entry = avcB),
        "b-45.m4s" to Mp4Bytes.segment(2, 8_100_000, listOf(Sample(90_000, byteArrayOf(7), 0), Sample(90_000, byteArrayOf(8), Fmp4.NON_SYNC))),
        "a.vtt" to "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHaupt\n".encodeToByteArray(),
        "b.vtt" to "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nWerbung\n".encodeToByteArray(),
    )

    private fun reader(asked: MutableList<String> = mutableListOf()): Pair<DashHlsPresentation, DashHlsMediaIo> {
        val presentation = DashHls.presentation(joined.periods.first())
        return presentation to DashHlsMediaIo(presentation, joined, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            val name = url.substringAfterLast('/')
            asked += name
            BytesMediaIo(checkNotNull(files[name]) { "no $url" })
        }, null, { 0L })
    }

    /** [JOINED_XML] with an event stream in each Period (#702). */
    private val withEvents = parse(
        JOINED_XML
            .replace(
                """<Period id="main" start="PT0S" duration="PT5S">""",
                """<Period id="main" start="PT0S" duration="PT5S">""" +
                    """<EventStream schemeIdUri="urn:example:chapters" value="1" timescale="1000">""" +
                    """<Event presentationTime="2500" duration="1000" id="7" messageData="Chapter, two"/>""" +
                    """<Event presentationTime="bad" id="8"/></EventStream>""",
            )
            .replace(
                """<Period id="ad" duration="PT4S">""",
                """<Period id="ad" duration="PT4S">""" +
                    """<EventStream schemeIdUri="urn:scte:scte35:2014:xml+bin" timescale="90000" presentationTimeOffset="90000">""" +
                    """<Event presentationTime="180000" contentEncoding="base64">/DAgAAA=</Event></EventStream>""",
            ),
    )

    @Test
    fun theEventsOfAPeriodAreReadFromItsStartWithTheirOffsetTakenOff() {
        val (main, ad) = withEvents.periods
        val chapter = main.events.single()
        assertEquals(2_500L, chapter.position.inWholeMilliseconds)
        assertEquals(1_000L, chapter.duration?.inWholeMilliseconds)
        assertEquals("urn:example:chapters", chapter.schemeIdUri)
        assertEquals("1", chapter.value)
        assertEquals("7", chapter.id)
        assertEquals("Chapter, two", chapter.messageData.decodeToString())
        val splice = ad.events.single()
        assertEquals(1_000L, splice.position.inWholeMilliseconds, "two seconds of ticks less one of offset")
        assertNull(splice.duration)
        assertNull(splice.id)
        assertContentEquals(byteArrayOf(0xFC.toByte(), 0x30, 0x20, 0, 0), splice.messageData)
    }

    @Test
    fun theStandInWritesEachEventAndPeriodStartBeforeItsSegment() = runTest {
        val presentation = DashHls.presentation(withEvents.periods.first())
        val io = DashHlsMediaIo(presentation, withEvents, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            BytesMediaIo(checkNotNull(files[url.substringAfterLast('/')]) { "no $url" })
        }, null, { 0L })
        val video = presentation.tracks.single { it.role == DashHlsRole.Video }
        val text = io.openRelated(video.address)!!.readAll().decodeToString()
        val segments = assertNotNull(readDatedPlaylist(text, video.address)).segments
        val events = segments.map { segment -> segment.events.map { it::class.simpleName to it.position.inWholeMilliseconds } }
        assertEquals(
            listOf(
                listOf("PeriodStart" to 0L),
                // The chapter half a second into the second segment.
                listOf("DashEvent" to 500L),
                emptyList(),
                // The second Period starts with its segment, and its splice a second in.
                listOf("PeriodStart" to 0L, "DashEvent" to 1_000L),
                emptyList(),
            ),
            events,
        )
        val start = segments[3].events.first() as PeriodStart
        assertEquals("ad", start.id)
        assertEquals(5_000L, start.start.inWholeMilliseconds)
        assertEquals(4_000L, start.duration?.inWholeMilliseconds)
        val chapter = segments[1].events.single() as DashEvent
        assertEquals("Chapter, two", chapter.messageData.decodeToString())
    }

    @Test
    fun eachPeriodsSegmentsFollowTheLastOnesInOnePlaylist() = runTest {
        val (presentation, io) = reader()
        val video = presentation.tracks.single { it.role == DashHlsRole.Video }
        val playlist = io.openRelated(video.address)!!.readAll().decodeToString().lines()
        val root = "https://${DashHls.HOST}/0-0"
        assertEquals(
            listOf(
                "#EXT-X-MAP:URI=\"$root/init\"",
                "#EXTINF:2.000000,", "$root/p0/1",
                "#EXTINF:2.000000,", "$root/p0/2",
                // The Period ends one second into its third segment.
                "#EXTINF:1.000000,", "$root/p0/3",
                "#EXT-X-DISCONTINUITY",
                "#EXTINF:2.000000,", "$root/p5000000/45",
                "#EXTINF:2.000000,", "$root/p5000000/46",
                "#EXT-X-ENDLIST",
            ),
            // The stand-in's event tags (#702) have a test of their own.
            playlist.dropWhile { !it.startsWith("#EXT-X-MAP") }.filter { it.isNotBlank() && !it.startsWith("#EXT-X-KITEPLAYER-EVENT") },
        )
    }

    @Test
    fun aLaterPeriodIsServedOnThePresentationsTimelineAgainstTheFirstInitialization() = runTest {
        val asked = mutableListOf<String>()
        val (presentation, io) = reader(asked)
        val video = presentation.tracks.single { it.role == DashHlsRole.Video }
        io.openRelated(video.address)!!.readAll()
        val root = "https://${DashHls.HOST}/0-0"
        val base = Fmp4.tracks(io.openRelated("$root/init")!!.readAll()).single()
        assertEquals(1L to 1000L, base.id to base.timescale)
        io.openRelated("$root/p0/1")!!.readAll()
        val moved = Fmp4.samples(io.openRelated("$root/p5000000/45")!!.readAll(), base)
        // Its media time of 90 s is where the Period begins, five seconds in.
        assertEquals(listOf(5000L, 6000L), moved.map { it.decodeTime })
        assertEquals(listOf(true, false), moved.map { it.isSync })
        assertContentEquals(byteArrayOf(0, 0, 0, 2, 0x67, 2, 0, 0, 0, 2, 0x68, 2, 7), moved[0].data, "its own parameter sets lead its sync sample")
        assertEquals(1, asked.count { it == "b-init.mp4" }, "an initialization is read once: $asked")
    }

    /**
     * A Period in another codec than the stream began with is a stream run of its own (#706). The
     * first open plays the first run, whose playlists end where it ends. An open by the second
     * run's key plays that run from its own initialization, with no warning. It was skipped.
     */
    @Test
    fun aPeriodInAnotherCodecIsAStreamRunOfItsOwn() = runTest {
        val hevc = files + ("b-init.mp4" to Mp4Bytes.init(2, 90_000, "vide", "hvc1"))
        fun open(): Pair<DashHlsPresentation, DashHlsMediaIo> {
            val presentation = DashHls.presentation(joined.periods.first())
            return presentation to DashHlsMediaIo(presentation, joined, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
                BytesMediaIo(checkNotNull(hevc[url.substringAfterLast('/')]) { "no $url" })
            }, null, { 0L })
        }
        val root = "https://${DashHls.HOST}/0-0"
        val (presentation, first) = open()
        val warnings = mutableListOf<PlaybackWarning>()
        first.setWarningSink { warnings += it }
        val playlist = first.openRelated(presentation.tracks.single { it.role == DashHlsRole.Video }.address)!!.readAll().decodeToString()
        assertTrue("$root/p0/1" in playlist && "p5000000" !in playlist, playlist)
        assertTrue(playlist.trimEnd().endsWith("#EXT-X-ENDLIST"), playlist)
        val runs = assertNotNull(first.runs())
        assertEquals(listOf("p0", "p5000000"), runs.runs.map { it.key })
        assertEquals(listOf(5_000_000L, 4_000_000L), runs.runs.map { it.duration?.micros })
        assertEquals(0, runs.playing)
        assertEquals(5_000_000L, runs.endsAt?.micros)

        val (_, second) = open()
        second.setWarningSink { warnings += it }
        assertTrue(second.startAt("p5000000"))
        val standIn = second.openRelated(DashHls.presentation(joined.periods.first()).masterAddress)!!.readAll().decodeToString()
        val video = standIn.lines().first { it.startsWith("http") && "m3u8" in it }
        val own = second.openRelated(video)!!.readAll().decodeToString()
        assertTrue("$root/p5000000/45" in own && "$root/p0/" !in own, own)
        assertTrue("#EXT-X-DISCONTINUITY" !in own, "the run starts with no discontinuity: $own")
        assertContentEquals(hevc["b-init.mp4"], second.openRelated("$root/init")!!.readAll(), "the run's own initialization")
        assertEquals(1, second.runs()?.playing)
        assertTrue(warnings.isEmpty(), "a stream run warned: $warnings")
    }

    /**
     * A Period whose manifest states the codec the stream began with, while its initialization is
     * another, is still skipped, and the app hears so once, with both codecs named (#706).
     */
    @Test
    fun aPeriodWhoseManifestHidesAnotherCodecIsSkippedWithOneWarning() = runTest {
        val hevc = files + ("b-init.mp4" to Mp4Bytes.init(2, 90_000, "vide", "hvc1"))
        val stated = parse(
            JOINED_XML
                .replace("""<Representation id="v" bandwidth="500000"/>""", """<Representation id="v" codecs="avc1.42c01e" bandwidth="500000"/>""")
                .replace("""<Representation id="v" bandwidth="400000"/>""", """<Representation id="v" codecs="avc1.42c01e" bandwidth="400000"/>"""),
        )
        val presentation = DashHls.presentation(stated.periods.first())
        val io = DashHlsMediaIo(presentation, stated, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            BytesMediaIo(checkNotNull(hevc[url.substringAfterLast('/')]) { "no $url" })
        }, null, { 0L })
        val warnings = mutableListOf<PlaybackWarning>()
        io.setWarningSink { warnings += it }
        val video = presentation.tracks.single { it.role == DashHlsRole.Video }
        io.openRelated(video.address)!!.readAll()
        assertNull(io.runs(), "the manifest says one codec, so the presentation is one stream run")
        val root = "https://${DashHls.HOST}/0-0"
        io.openRelated("$root/init")!!.readAll()
        io.openRelated("$root/p0/1")!!.readAll()
        assertTrue(warnings.isEmpty(), "the first Period warned: $warnings")
        repeat(2) { assertFailsWith<DashUnsupportedException> { io.openRelated("$root/p5000000/45") } }
        val skipped = warnings.filterIsInstance<PlaybackWarning.SegmentSkipped>()
        assertEquals(1, skipped.size, "one warning for the Period: $warnings")
        assertTrue("cannot play in a stream that began" in skipped.single().detail, skipped.single().detail)
        assertTrue(skipped.single().uri.endsWith("b-45.m4s"), skipped.single().uri)
    }

    @Test
    fun aLaterPeriodsSubtitlesMoveToWhereThePeriodBegins() = runTest {
        val (presentation, io) = reader()
        val german = presentation.tracks.single { it.role == DashHlsRole.Subtitles }
        val addresses = io.openRelated(german.address)!!.readAll().decodeToString().lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, addresses.size, "one subtitle file in each Period")
        assertTrue("00:00:01.000 --> 00:00:02.000" in io.openRelated(addresses[0])!!.readAll().decodeToString())
        assertTrue("00:00:06.000 --> 00:00:07.500\nWerbung" in io.openRelated(addresses[1])!!.readAll().decodeToString())
    }

    /**
     * A joined Period's media segment addressed by byte range is read up to the media limit, not
     * the 16 MiB of an index read, which refused and skipped one of 20 MiB (#752).
     */
    @Test
    fun aJoinedPeriodsByteRangeSegmentOfTwentyMibIsRead() = runTest {
        val big = Mp4Bytes.segment(2, 8_100_000, listOf(Sample(90_000, ByteArray(20 shl 20) { 5 }, 0)))
        val manifest = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT9S">
                <Period id="main" start="PT0S" duration="PT5S">
                    <AdaptationSet id="1" contentType="video" mimeType="video/mp4">
                        <SegmentTemplate media="a-${'$'}Number${'$'}.m4s" initialization="a-init.mp4" timescale="1000" duration="2000"/>
                        <Representation id="v" bandwidth="500000"/>
                    </AdaptationSet>
                </Period>
                <Period id="ad" duration="PT1S">
                    <AdaptationSet id="1" contentType="video" mimeType="video/mp4">
                        <Representation id="v" bandwidth="400000">
                            <BaseURL>b.mp4</BaseURL>
                            <SegmentList timescale="90000" duration="90000" presentationTimeOffset="8100000">
                                <Initialization sourceURL="b-init.mp4"/>
                                <SegmentURL mediaRange="0-${big.size - 1}"/>
                            </SegmentList>
                        </Representation>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        )
        val served = files + ("b.mp4" to big)
        val presentation = DashHls.presentation(manifest.periods.first())
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            BytesMediaIo(checkNotNull(served[url.substringAfterLast('/')]) { "no $url" })
        }, null, { 0L })
        val video = presentation.tracks.single { it.role == DashHlsRole.Video }
        val playlist = io.openRelated(video.address)!!.readAll().decodeToString().lines()
        val last = playlist.last { it.startsWith("https://") }
        val root = "https://${DashHls.HOST}/0-0"
        val base = Fmp4.tracks(io.openRelated("$root/init")!!.readAll()).single()
        val moved = Fmp4.samples(io.openRelated(last)!!.readAll(), base)
        assertEquals(20 shl 20, moved.single().data.size - 12, "the 20 MiB segment was not served whole")
    }

    // Joined once at the end: growing one array per read copies 20 MiB thousands of times, which
    // takes Kotlin/Native past the test's time limit.
    private suspend fun MediaIo.readAll(): ByteArray {
        val chunks = mutableListOf<ByteArray>()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            chunks += buffer.copyOf(count)
        }
        val out = ByteArray(chunks.sumOf { it.size })
        var at = 0
        for (chunk in chunks) {
            chunk.copyInto(out, at)
            at += chunk.size
        }
        return out
    }

    /** Bytes in memory, seekable, as a segment reader serves them. */
    private class BytesMediaIo(private val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position.toInt()
        }

        override fun close() {}
    }
}
