package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Sample
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A live presentation whose refresh adds a Period in another codec (#706): the playing stream run
 * ends once the next one is listed, and an open by the next run's key starts at its first segment.
 */
class DashLiveRunsTest {

    private val base = "https://cdn.test/live/manifest.mpd"

    /** The time of day is the presentation's time: its availability starts at zero. */
    private var now = 0L

    private val asked = mutableListOf<String>()

    private val avc = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1), pps = byteArrayOf(0x68, 1))

    private val files = mapOf(
        "a-v-init.mp4" to Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avc),
        "b-v-init.mp4" to Mp4Bytes.init(1, 1000, "vide", "hvc1"),
        "a-s-init.mp4" to Mp4Bytes.init(2, 1000, "soun", "mp4a"),
        "b-s-init.mp4" to Mp4Bytes.init(2, 1000, "soun", "mp4a"),
    )

    /** A segment of [name]'s track, two samples of one second each from its Period's own time. */
    private fun segment(name: String): ByteArray {
        val number = name.substringAfterLast('-').substringBefore('.').toLong()
        val track = if ("-v-" in name) 1L else 2L
        return Mp4Bytes.segment(track, (number - 1) * 2000, listOf(Sample(1000, byteArrayOf(1), 0), Sample(1000, byteArrayOf(2), Fmp4.NON_SYNC)))
    }

    private fun period(name: String, start: Int, video: String?, audio: String?) =
        """<Period id="$name" start="PT${start}S">""" +
            """<AdaptationSet contentType="video" mimeType="video/mp4"><Representation id="v" bandwidth="300000"${video?.let { " codecs=\"$it\"" } ?: ""}>""" +
            """<SegmentTemplate timescale="1000" duration="2000" startNumber="1" initialization="$name-v-init.mp4" media="$name-v-${'$'}Number${'$'}.m4s"/>""" +
            "</Representation></AdaptationSet>" +
            """<AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en"><Representation id="s" bandwidth="96000"${audio?.let { " codecs=\"$it\" audioSamplingRate=\"48000\"" } ?: ""}>""" +
            """<SegmentTemplate timescale="1000" duration="2000" startNumber="1" initialization="$name-s-init.mp4" media="$name-s-${'$'}Number${'$'}.m4s"/>""" +
            "</Representation></AdaptationSet></Period>"

    /** The live manifest: Period a in H.264 from zero, and with [second] Period b in HEVC from ten seconds. */
    private fun manifest(second: Boolean, codecs: Boolean = true): DashManifest = DashManifestParser.parse(
        """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT1S" timeShiftBufferDepth="PT60S">""" +
            period("a", 0, "avc1.42c01e".takeIf { codecs }, "mp4a.40.2".takeIf { codecs }) +
            (if (second) period("b", 10, "hvc1.1.6.L60.90".takeIf { codecs }, "mp4a.40.2".takeIf { codecs }) else "") +
            "</MPD>",
        base,
        DashUrlPolicy.Default,
    )

    private fun reader(first: DashManifest, refreshed: () -> DashManifest): DashHlsMediaIo {
        val presentation = DashHls.presentation(first.periods.first(), live = true)
        return DashHlsMediaIo(presentation, first, base, DashUrlPolicy.Default, { url ->
            val name = url.substringAfterLast('/')
            asked += name
            BytesMediaIo(files[name] ?: segment(name))
        }, { refreshed() }, { now })
    }

    private suspend fun DashHlsMediaIo.playlistOf(role: DashHlsRole): String {
        val master = readAll().decodeToString()
        val address = master.lines().first { line ->
            line.startsWith("https://") && line.endsWith(".m3u8") && (role != DashHlsRole.Video || "#EXT-X-MEDIA" !in line)
        }
        val track = if (role == DashHlsRole.Video) address else master.lines().first { "TYPE=AUDIO" in it }.substringAfter("URI=\"").substringBefore('"')
        seek(0)
        return checkNotNull(openRelated(track)).readAll().decodeToString()
    }

    private fun media(playlist: String): List<String> = playlist.lines().filter { it.startsWith("https://") }

    @Test
    fun aLiveRunEndsOnceARefreshListsAPeriodInAnotherCodec() = runTest {
        var second = false
        val io = reader(manifest(second = false)) { manifest(second) }
        val warnings = mutableListOf<PlaybackWarning>()
        io.setWarningSink { warnings += it }
        now = 6_000_000L
        val early = io.playlistOf(DashHlsRole.Video)
        assertEquals(3, media(early).size, early)
        assertFalse("#EXT-X-ENDLIST" in early, early)
        // FFmpeg reads from the second segment, at two seconds.
        checkNotNull(io.openRelated(media(early)[1])).readAll()
        assertNull(io.runs(), "one run listed")

        // The refresh names Period b, whose first segment does not exist yet: nothing ends.
        second = true
        now = 8_000_000L
        val named = io.playlistOf(DashHlsRole.Video)
        assertFalse("#EXT-X-ENDLIST" in named, named)
        assertTrue(media(named).none { "p10000000" in it }, "a Period in another codec joined the run: $named")
        assertNull(io.runs(), "a run with no segment yet is not listed")

        // Once Period b lists a segment, the run of Period a ends where Period b starts.
        now = 12_500_000L
        val ended = io.playlistOf(DashHlsRole.Video)
        assertTrue(ended.trimEnd().endsWith("#EXT-X-ENDLIST"), ended)
        assertEquals(4, media(ended).size, "every segment of Period a from the one read, and none of b: $ended")
        val runs = assertNotNull(io.runs())
        assertEquals(listOf("p0", "p10000000"), runs.runs.map { it.key })
        assertEquals(0, runs.playing)
        assertTrue(runs.live)
        assertEquals(10_000_000L, runs.runs[0].duration?.micros)
        assertNull(runs.runs[1].duration, "the last run has no stated length yet")
        // The packets of the second segment carry two seconds, so the end is at ten, not eight (#706).
        assertEquals(10_000_000L, runs.endsAt?.micros, "the run ends where Period b starts, in the time of the open's packets")
        assertTrue(warnings.isEmpty(), "a stream run warned: $warnings")
    }

    @Test
    fun aLiveRunOpenedByKeyStartsAtItsFirstSegment() = runTest {
        now = 12_500_000L
        val io = reader(manifest(second = true)) { manifest(second = true) }
        assertTrue(io.startAt("p10000000"))
        val video = io.playlistOf(DashHlsRole.Video)
        assertTrue("#EXT-X-START:TIME-OFFSET=0" in video, video)
        assertEquals(1, media(video).size, video)
        assertTrue("/p10000000/1" in media(video).single(), video)
        assertFalse("#EXT-X-DISCONTINUITY" in video, video)
        assertFalse("#EXT-X-ENDLIST" in video, "the run at the live edge goes on: $video")
        val init = video.lines().first { it.startsWith("#EXT-X-MAP") }.substringAfter("URI=\"").substringBefore('"')
        assertContentEquals(files["b-v-init.mp4"], checkNotNull(io.openRelated(init)).readAll(), "the run's own initialization")
        val runs = assertNotNull(io.runs())
        assertEquals(listOf("p0", "p10000000"), runs.runs.map { it.key })
        assertEquals(1, runs.playing)
        assertNull(runs.endsAt)
    }

    @Test
    fun aLiveReaderNeverAskedServesTheLastListedRun() = runTest {
        now = 12_500_000L
        val io = reader(manifest(second = true)) { manifest(second = true) }
        val video = io.playlistOf(DashHlsRole.Video)
        assertTrue(media(video).all { "/p10000000/" in it }, video)
        assertFalse("#EXT-X-START:TIME-OFFSET=0" in video, "an open at the live edge starts where FFmpeg chooses: $video")
        assertEquals(1, io.runs()?.playing)
        // An open asked for a run that is not listed serves the last listed one.
        now = 9_000_000L
        val early = reader(manifest(second = true)) { manifest(second = true) }
        assertFalse(early.startAt("p10000000"), "a run with no segment yet cannot be served")
        assertTrue(media(early.playlistOf(DashHlsRole.Video)).all { "/p0/" in it })
    }

    /**
     * A refresh whose Periods state no codec is cut by their initializations, which the plan reads
     * while the reader holds its own lock. Through the reader's cache of initializations, which
     * takes that lock, the playlist waited on itself for ever.
     */
    @Test
    fun aRefreshThatReadsTheInitializationsToCutDoesNotWaitOnItself() = runTest {
        var second = false
        val io = reader(manifest(second = false, codecs = false)) { manifest(second, codecs = false) }
        now = 6_000_000L
        io.playlistOf(DashHlsRole.Video)
        second = true
        now = 12_500_000L
        val ended = withTimeout(5.seconds) { io.playlistOf(DashHlsRole.Video) }
        assertTrue(ended.trimEnd().endsWith("#EXT-X-ENDLIST"), ended)
        assertEquals(listOf("p0", "p10000000"), io.runs()?.runs?.map { it.key })
        assertTrue("b-v-init.mp4" in asked, "the initializations decided: $asked")
    }

    private suspend fun MediaIo.readAll(): ByteArray {
        var out = ByteArray(0)
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            out += buffer.copyOf(count)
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
