package io.github.yuroyami.kiteplayer.network.dash

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A Period that starts inside its media file plays that part of the file (#1084). */
class DashPeriodOffsetTest {

    private val base = "https://cdn.test/vod/movie.mpd"

    /** A segment index of [seconds] fragments of one second and ten bytes, whose first starts at [firstMillis]. */
    private fun indexed(seconds: Int, firstMillis: Long = 0): ByteArray {
        val references = (0 until seconds).fold(ByteArray(0)) { all, _ -> all + Mp4Bytes.u32(10) + Mp4Bytes.u32(1_000) + Mp4Bytes.u32(0x9000_0000) }
        val fields = Mp4Bytes.u32(1) + Mp4Bytes.u32(1_000) + Mp4Bytes.u32(firstMillis) + Mp4Bytes.u32(0) + byteArrayOf(0, 0, 0, seconds.toByte())
        return Mp4Bytes.fullBox("sidx", 0, 0, fields + references) + ByteArray(10 * seconds)
    }

    private fun webm(seconds: Int) = WebmBytes.file(List(seconds) { it * 1_000L }, 10, seconds * 1_000.0).bytes

    private val files = mapOf(
        "film.mp4" to indexed(8), "ad.mp4" to indexed(2), "late.mp4" to indexed(4, firstMillis = 60_000),
        "film.webm" to webm(8), "ad.webm" to webm(2),
    )

    private fun period(file: String, duration: String, offset: Long): String =
        """<Period duration="$duration"><AdaptationSet mimeType="video/${file.substringAfter('.')}"><Representation id="v" bandwidth="1000">""" +
            """<BaseURL>$file</BaseURL><SegmentBase timescale="1000" presentationTimeOffset="$offset"/></Representation></AdaptationSet></Period>"""

    private suspend fun playlistOf(periods: String, duration: String): List<String> {
        val manifest = DashManifestParser.parse("""<MPD type="static" mediaPresentationDuration="$duration">$periods</MPD>""", base)
        val presentation = DashHls.presentation(manifest.periods.first())
        val reader = DashHlsMediaIo(
            presentation, manifest, base, DashUrlPolicy.Default,
            { url -> BytesIo(checkNotNull(files[url.substringAfterLast('/')]) { "no $url" }) }, null, { 0L },
        )
        return checkNotNull(reader.openRelated(presentation.tracks.first().address)).text().lines()
    }

    private fun List<String>.starts(): List<String> =
        filter { it.startsWith("https://") }.map { it.substringAfterLast('/') }

    @Test
    fun aFilmSplitByAnAdPlaysOnAfterIt() = runTest {
        for (type in listOf("mp4", "webm")) {
            val periods = period("film.$type", "PT4S", 0) + period("ad.$type", "PT2S", 0) + period("film.$type", "PT4S", 4_000)
            assertEquals(listOf("1", "2", "3", "4", "1", "2", "5", "6", "7", "8"), playlistOf(periods, "PT10S").starts(), type)
        }
    }

    @Test
    fun onePeriodInsideAFileListsItsOwnPart() = runTest {
        for (type in listOf("mp4", "webm")) {
            val lines = playlistOf(period("film.$type", "PT2S", 4_000), "PT2S")
            assertEquals(2, lines.starts().size, "$type: $lines")
            assertTrue("#EXT-X-MEDIA-SEQUENCE:5" in lines, "$type: $lines")
        }
    }

    @Test
    fun aPeriodThatStartsInsideAFragmentCountsOnlyItsOwnPart() = runTest {
        val periods = period("ad.mp4", "PT2S", 0) + period("film.mp4", "PT2S", 4_500)
        val lines = playlistOf(periods, "PT4S")
        assertEquals(listOf("1", "2", "5", "6", "7"), lines.starts())
        assertEquals(listOf("1.000000", "1.000000", "0.500000", "1.000000", "0.500000"), lines.lengths())
    }

    /** A manifest that states no offset for media that starts late has always played, and plays on. */
    @Test
    fun aFileWhoseTimesFitNoPartOfThePeriodCountsFromItsFirstFragment() = runTest {
        assertEquals(4, playlistOf(period("late.mp4", "PT4S", 0), "PT4S").starts().size)
    }

    @Test
    fun aTimelineLeavesOutWhatEndsBeforeThePeriodStarts() = runTest {
        val manifest = DashManifestParser.parse(
            """<MPD type="static" mediaPresentationDuration="PT4S"><Period><AdaptationSet mimeType="video/mp4">
                <SegmentTemplate media="v-${'$'}Time${'$'}.m4s" timescale="1000" presentationTimeOffset="4000">
                    <SegmentTimeline><S t="0" d="2000" r="9"/></SegmentTimeline></SegmentTemplate>
                <Representation id="v" bandwidth="1"/></AdaptationSet></Period></MPD>""",
            base,
        )
        val period = manifest.periods.single()
        val plan = DashManifestParser.timedPlan(manifest, period, period.adaptationSets.single().representations.single(), DashUrlPolicy.Default, null)
        assertEquals(listOf("v-4000.m4s", "v-6000.m4s"), plan!!.segments.map { it.url.substringAfterLast('/') })
        assertEquals(listOf(3L, 4L), plan.segments.map { it.number })
        assertEquals(listOf(0L, 2_000_000L), plan.segments.map { it.startMicros })
    }

    private fun List<String>.lengths(): List<String> = filter { it.startsWith("#EXTINF:") }.map { it.removePrefix("#EXTINF:").removeSuffix(",") }
}
