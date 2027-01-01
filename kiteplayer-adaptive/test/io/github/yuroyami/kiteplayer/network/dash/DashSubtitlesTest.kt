package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Sample
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import kotlin.test.Test
import kotlin.test.assertEquals

/** The samples of a DASH subtitle track as cues on the presentation's timeline (#402). */
class DashSubtitlesTest {

    private fun ttml(vararg paragraphs: String) =
        """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>${paragraphs.joinToString("")}</div></body></tt>"""

    private val stpp = Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "subt", sampleEntry = "stpp")
    private val wvtt = Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "text", sampleEntry = "wvtt")

    private fun cues(init: ByteArray, segment: ByteArray) = DashSubtitles.mp4Cues(init, segment).map { Triple(it.startMicros, it.endMicros, it.text) }

    @Test
    fun anStppSampleWhoseTimesCountFromTheTrackStartKeepsThem() {
        val doc = ttml("""<p begin="00:01:00.500" end="00:01:01.500">sixty</p>""")
        val segment = Mp4Bytes.segment(1, decodeTime = 60_000, listOf(Sample(2000, doc.encodeToByteArray())))
        assertEquals(listOf(Triple(60_500_000L, 61_500_000L, "sixty")), cues(stpp, segment))
    }

    @Test
    fun anStppSampleWhoseTimesCountFromItsOwnStartIsMovedThere() {
        val doc = ttml("""<p begin="0.5s" end="1.5s">relative</p>""")
        val segment = Mp4Bytes.segment(1, decodeTime = 60_000, listOf(Sample(2000, doc.encodeToByteArray())))
        assertEquals(listOf(Triple(60_500_000L, 61_500_000L, "relative")), cues(stpp, segment))
    }

    @Test
    fun aCueIsCutToTheSampleItCameIn() {
        // Packagers repeat a cue that spans two segments in both, so each keeps only its own part.
        val doc = ttml("""<p begin="00:00:59" end="00:01:03">across</p>""")
        val segment = Mp4Bytes.segment(1, decodeTime = 60_000, listOf(Sample(2000, doc.encodeToByteArray())))
        assertEquals(listOf(Triple(60_000_000L, 62_000_000L, "across")), cues(stpp, segment))
    }

    @Test
    fun wvttSamplesGiveTheirCuesAndAnEmptySampleGivesNone() {
        val segment = Mp4Bytes.segment(
            1,
            decodeTime = 10_000,
            listOf(
                Sample(2000, Mp4Bytes.wvttSample("Hello <i>there</i>")),
                Sample(1000, Mp4Bytes.wvttSample()),
                Sample(2000, Mp4Bytes.wvttSample("top", "bottom")),
            ),
        )
        assertEquals(
            listOf(
                Triple(10_000_000L, 12_000_000L, "Hello <i>there</i>"),
                Triple(13_000_000L, 15_000_000L, "top"),
                Triple(13_000_000L, 15_000_000L, "bottom"),
            ),
            cues(wvtt, segment),
        )
    }

    /** A file with every setting, packed as `wvtt`, draws as the file does (#1585). */
    @Test
    fun wvttSamplesDrawAsTheFileTheyWereMadeFrom() {
        val header = "WEBVTT\n\nSTYLE\n::cue(.name) { color: yellow }\n::cue(#sign) { color: lime }"
        val cues = listOf(
            Triple(null, "line:10%,start position:20% size:50% align:left", "top left"),
            Triple("sign", "line:-2 align:right", "by number"),
            Triple(null, "vertical:rl line:80% align:center", "<c.name>Anna</c> down"),
            Triple(null, "", "<v Bob>plain"),
        )
        val file = WebVttParser.parse(
            header + "\n\n" + cues.withIndex().joinToString("\n\n") { (i, cue) ->
                (cue.first?.let { "$it\n" } ?: "") + "00:0$i.000 --> 00:0${i + 1}.000 ${cue.second}\n${cue.third}"
            },
        )
        val entry = Mp4Bytes.box("wvtt", ByteArray(8) + Mp4Bytes.box("vttC", header.encodeToByteArray()))
        val init = Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "text", sampleEntry = "wvtt", entry = entry)
        val segment = Mp4Bytes.segment(1, 0, cues.map { Sample(1000, Mp4Bytes.wvttCue(it.third, it.second, it.first)) })
        val packed = DashSubtitles.mp4Cues(init, segment).map { checkNotNull(it.whole).copy(startMicros = it.startMicros, endMicros = it.endMicros) }
        assertEquals(4, file.size)
        assertEquals(file, packed)
    }

    /** A cue that stays while another comes and goes is in three samples, and is one cue. */
    @Test
    fun aCueInSeveralSamplesIsOneCue() {
        val stays = Mp4Bytes.wvttCue("stays", "line:10%", null)
        val segment = Mp4Bytes.segment(
            1,
            0,
            listOf(Sample(1000, stays), Sample(1000, stays + Mp4Bytes.wvttCue("passes", "", null)), Sample(1000, stays), Sample(1000, Mp4Bytes.wvttSample()), Sample(1000, stays)),
        )
        assertEquals(
            listOf(Triple(0L, 3_000_000L, "stays"), Triple(1_000_000L, 2_000_000L, "passes"), Triple(4_000_000L, 5_000_000L, "stays")),
            cues(wvtt, segment),
        )
    }

    @Test
    fun cuesAreMovedOntoThePicturesTimeline() {
        val moved = DashSubtitles.shift(listOf(TimedCue(1_000_000, 2_000_000, "x")), 5_000_000)
        assertEquals(listOf(6_000_000L to 7_000_000L), moved.map { it.startMicros to it.endMicros })
    }

    @Test
    fun aTimeWithMoreDigitsThanAnyHourIsNoTime() {
        val text = "WEBVTT\n\n${"9".repeat(40)}:00:01.000 --> 00:00:02.000\nx\n"
        kotlin.test.assertTrue("9".repeat(40) in DashSubtitles.shiftWebVtt(text, 1_000_000L))
    }
}
