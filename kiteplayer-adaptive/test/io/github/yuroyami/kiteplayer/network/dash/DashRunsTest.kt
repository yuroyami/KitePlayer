package io.github.yuroyami.kiteplayer.network.dash

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The cut of a DASH presentation into stream runs, where a Period's codec changes (#706). */
class DashRunsTest {

    private fun parse(xml: String) = DashManifestParser.parse(xml, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default)

    private fun video(codecs: String?, init: String = "v-init.mp4") =
        """<AdaptationSet id="0" contentType="video" mimeType="video/mp4">""" +
            """<SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="$init" timescale="1000" duration="2000"/>""" +
            """<Representation id="v"${codecs?.let { " codecs=\"$it\"" } ?: ""} bandwidth="500000"/></AdaptationSet>"""

    private fun audio(codecs: String = "mp4a.40.2", rate: Int? = 48_000, channels: Int? = 2) =
        """<AdaptationSet id="1" contentType="audio" mimeType="audio/mp4" lang="en">""" +
            """<SegmentTemplate media="a-${'$'}Number${'$'}.m4s" initialization="a-init.mp4" timescale="1000" duration="2000"/>""" +
            """<Representation id="a" codecs="$codecs" bandwidth="96000"${rate?.let { " audioSamplingRate=\"$it\"" } ?: ""}>""" +
            (channels?.let { """<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="$it"/>""" } ?: "") +
            "</Representation></AdaptationSet>"

    private fun manifest(vararg periods: String) = parse(
        """<MPD type="static" mediaPresentationDuration="PT${periods.size * 10}S">""" +
            periods.withIndex().joinToString("") { (index, sets) -> """<Period id="p$index" start="PT${index * 10}S" duration="PT10S">$sets</Period>""" } +
            "</MPD>",
    )

    /** Plans with no initialization to read: every test that states its attributes needs none. */
    private suspend fun plan(manifest: DashManifest, inits: Map<String, ByteArray> = emptyMap()): List<DashRunPlan> {
        val asked = mutableListOf<String>()
        return DashRuns.plan(manifest) { timing, _, representation ->
            val name = representation.segmentTemplate?.initialization ?: return@plan null
            asked += name
            inits["${timing.period.id}/$name"] ?: inits[name]
        }
    }

    @Test
    fun aPeriodInAnotherPictureCodecStartsAStreamRun() = runTest {
        val runs = plan(manifest(video("avc1.64001f") + audio(), video("hvc1.1.6.L93.90") + audio(), video("avc1.64001f") + audio()))
        assertEquals(listOf("p0", "p10000000", "p20000000"), runs.map { it.key })
        assertEquals(listOf(10_000_000L, 10_000_000L, 10_000_000L), runs.map { it.durationMicros })
    }

    @Test
    fun periodsOfOneCodecFamilyShareAStreamRun() = runTest {
        val runs = plan(manifest(video("avc1.64001f") + audio(), video("avc3.640028") + audio(), video("avc1.42c01e") + audio()))
        assertEquals(listOf("p0"), runs.map { it.key })
        assertEquals(listOf(3), runs.map { it.timings.size })
        assertEquals(30_000_000L, runs.single().durationMicros)
    }

    @Test
    fun aSoundAtAnotherRateOrWithOtherChannelsStartsAStreamRun() = runTest {
        val rate = plan(manifest(video("avc1.64001f") + audio(rate = 48_000), video("avc1.64001f") + audio(rate = 44_100)))
        assertEquals(2, rate.size, "another sample rate")
        val channels = plan(manifest(video("avc1.64001f") + audio(channels = 2), video("avc1.64001f") + audio(channels = 6)))
        assertEquals(2, channels.size, "other channels")
        val codec = plan(manifest(video("avc1.64001f") + audio(codecs = "mp4a.40.2"), video("avc1.64001f") + audio(codecs = "ec-3")))
        assertEquals(2, codec.size, "another sound codec")
    }

    @Test
    fun aSubtitleSetNeverStartsAStreamRun() = runTest {
        val text = """<AdaptationSet contentType="text" mimeType="text/vtt" lang="de"><Representation id="de" bandwidth="1000"><BaseURL>s.vtt</BaseURL></Representation></AdaptationSet>"""
        val runs = plan(manifest(video("avc1.64001f") + audio(), video("avc1.64001f") + audio() + text))
        assertEquals(1, runs.size)
    }

    @Test
    fun withoutCodecsTheInitializationsDecide() = runTest {
        val avcA = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1), pps = byteArrayOf(0x68, 1))
        val avcB = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 2), pps = byteArrayOf(0x68, 2))
        val first = Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avcA)
        val inits = mapOf(
            "p0/v-init.mp4" to first,
            "p1/v-init.mp4" to Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avcB),
            "p2/v-init.mp4" to Mp4Bytes.init(2, 90_000, "vide", "hvc1"),
        )
        val runs = plan(manifest(video(null) + audio(), video(null) + audio(), video(null) + audio()), inits)
        assertEquals(listOf("p0", "p20000000"), runs.map { it.key }, "the H.264 Periods join and the HEVC one starts its own")
    }

    private fun language(lang: String) =
        """<AdaptationSet id="$lang" contentType="audio" mimeType="audio/mp4" lang="$lang">""" +
            """<SegmentTemplate media="$lang-${'$'}Number${'$'}.m4s" initialization="$lang-init.mp4" timescale="1000" duration="2000"/>""" +
            """<Representation id="$lang" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000">""" +
            """<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="2"/>""" +
            "</Representation></AdaptationSet>"

    /** A run's tracks come from its widest Period, which may come after its first (#1018). */
    @Test
    fun aRunTakesItsTracksFromThePeriodThatOffersTheMost() = runTest {
        val runs = plan(manifest(video("avc1.64001f") + language("en"), video("avc1.64001f") + language("en") + language("fr")))
        assertEquals(1, runs.size)
        assertEquals("p10000000", runs.single().standIn.key)
    }

    /** Two Periods that each offer a language the other lacks cannot share one Period's tracks (#1018). */
    @Test
    fun periodsThatEachOfferALanguageTheOtherLacksAreRunsOfTheirOwn() = runTest {
        val runs = plan(manifest(video("avc1.64001f") + language("en") + language("de"), video("avc1.64001f") + language("en") + language("fr")))
        assertEquals(listOf("p0", "p10000000"), runs.map { it.key })
    }

    /** A Period with no sound, or one that brings sound to a run without it, starts a run (#1018). */
    @Test
    fun aPeriodWithOrWithoutSoundUnlikeTheRunStartsAStreamRun() = runTest {
        val runs = plan(manifest(video("avc1.64001f") + audio(), video("avc1.64001f"), video("avc1.64001f") + audio()))
        assertEquals(listOf("p0", "p10000000", "p20000000"), runs.map { it.key })
    }

    /**
     * A live stand-in is written before later Periods are known, so there the first Period's
     * tracks stay, and a Period with a language it lacks starts a run of its own (#1018).
     */
    @Test
    fun aLivePeriodWithALanguageTheRunLacksStartsAStreamRun() = runTest {
        val live = parse(
            """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">""" +
                """<Period id="p0" start="PT0S" duration="PT10S">${video("avc1.64001f") + language("en")}</Period>""" +
                """<Period id="p1" start="PT10S">${video("avc1.64001f") + language("en") + language("fr")}</Period></MPD>""",
        )
        assertEquals(listOf("p0", "p10000000"), plan(live).map { it.key })
        val narrower = parse(
            """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">""" +
                """<Period id="p0" start="PT0S" duration="PT10S">${video("avc1.64001f") + language("en") + language("fr")}</Period>""" +
                """<Period id="p1" start="PT10S">${video("avc1.64001f") + language("en")}</Period></MPD>""",
        )
        assertEquals(listOf("p0"), plan(narrower).map { it.key })
    }

    /** A new stand-in's extra sound is checked against the run's first Period, whose initialization its playlist names. */
    @Test
    fun aWiderPeriodWhoseExtraSoundIsInAnotherCodecStartsAStreamRun() = runTest {
        val ec3 = language("fr").replace("mp4a.40.2", "ec-3")
        val runs = plan(manifest(video("avc1.64001f") + language("en"), video("avc1.64001f") + language("en") + ec3))
        assertEquals(listOf("p0", "p10000000"), runs.map { it.key })
    }
}
