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
}
