package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.HlsVariant
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The stream runs of an HLS stream (#621), with no FFmpeg: where the variant switch cuts a stream
 * whose codec changes at an advertisement, and the playlists it serves for each run.
 */
class HlsRunsTest {

    private val low = "https://cdn.test/low.m3u8"
    private val high = "https://cdn.test/high.m3u8"
    private val subs = "https://cdn.test/subs.m3u8"
    private val sound = "https://cdn.test/sound.m3u8"

    private fun variant(line: String) = HlsVariant(0, 1, parseHlsAttributes(line))

    private val traits = listOf(
        variant("BANDWIDTH=1,RESOLUTION=320x180,CODECS=\"avc1.42c00d,mp4a.40.2\""),
        variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"avc1.42c01e,mp4a.40.2\""),
    )

    private class Stream {
        val files = mutableMapOf<String, ByteArray>()
        val asked = mutableListOf<String>()

        operator fun set(address: String, text: String) {
            files[address] = text.encodeToByteArray()
        }
    }

    private fun switchOver(
        stream: Stream,
        streamRun: String? = null,
        passThrough: Set<String> = emptySet(),
        apart: () -> Unit = {},
        leftOut: (String, String) -> Unit = { _, _ -> },
    ) = HlsVariantSwitch(
        addresses = listOf(low, high),
        traits = traits,
        initial = 0,
        choose = { 1 },
        openAddress = { address ->
            stream.asked += address
            stream.files[address]?.let { BytesMediaIo(it, address) }
        },
        leftOut = leftOut,
        streamRun = streamRun,
        passThrough = passThrough,
        apart = apart,
    )

    private fun avcInit(id: Long, timescale: Long, sps: Int): ByteArray =
        Mp4Bytes.init(id, timescale, "vide", Mp4Bytes.avc1(byteArrayOf(0x67, 0x64, 0, sps.toByte()), byteArrayOf(0x68, 1)))

    private val hevc = Mp4Bytes.init(2, 30_000, "vide", Mp4Bytes.hvc1(byteArrayOf(0x40, 1), byteArrayOf(0x42, 1), byteArrayOf(0x44, 1)))

    /**
     * A finished playlist: segments 10 to 12 under `[name]-init.mp4`, an advertisement of three
     * seconds under `[ad]-init.mp4` as segment 13, then segments 14 and 15 under the first map again.
     * Without [discontinuities] the parts are not marked.
     */
    private fun withAd(name: String, ad: String = "ad", discontinuities: Boolean = true) = buildString {
        val mark = if (discontinuities) "#EXT-X-DISCONTINUITY\n" else ""
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:3\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MEDIA-SEQUENCE:10\n")
        append("#EXT-X-MAP:URI=\"$name-init.mp4\"\n")
        for (n in 10..12) append("#EXTINF:2.000000,\n$name-$n.m4s\n")
        append(mark).append("#EXT-X-MAP:URI=\"$ad-init.mp4\"\n#EXTINF:3.000000,\n$ad-0.m4s\n")
        append(mark).append("#EXT-X-MAP:URI=\"$name-init.mp4\"\n")
        for (n in 13..14) append("#EXTINF:2.000000,\n$name-$n.m4s\n")
        append("#EXT-X-ENDLIST\n")
    }

    /** Two finished fMP4 variants at 90 kHz with an advertisement whose map is [adInit]. */
    private fun stream(adInit: ByteArray = hevc): Stream {
        val stream = Stream()
        stream[low] = withAd("low")
        stream[high] = withAd("high")
        stream.files["https://cdn.test/low-init.mp4"] = avcInit(1, 90_000, sps = 1)
        stream.files["https://cdn.test/high-init.mp4"] = avcInit(1, 90_000, sps = 2)
        stream.files["https://cdn.test/ad-init.mp4"] = adInit
        for (n in 10..14) {
            stream.files["https://cdn.test/low-$n.m4s"] = Mp4Bytes.segment(1, n * 180_000L, count = 60, duration = 3_000)
            stream.files["https://cdn.test/high-$n.m4s"] = Mp4Bytes.segment(1, n * 180_000L, count = 60, duration = 3_000)
        }
        stream.files["https://cdn.test/ad-0.m4s"] = Mp4Bytes.segment(2, 0, count = 90, duration = 1_000)
        return stream
    }

    private suspend fun MediaIo.text(): String = readPlaylist(this, "test").decodeToString().also { close() }

    private suspend fun MediaIo.bytes(): ByteArray = readPlaylist(this, "test").also { close() }

    /**
     * A finished stream whose advertisement is in another codec is cut into three runs, and the
     * first open serves the first run with its end (#621). The stream used to end at the
     * advertisement, which was left out with a warning.
     */
    @Test
    fun aFinishedStreamWithAnAdInAnotherCodecListsThreeRuns() = runTest {
        val stream = stream()
        val told = mutableListOf<String>()
        val switch = switchOver(stream, leftOut = { address, _ -> told += address })
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        val runs = assertNotNull(switch.runs(), "the stream was not cut into runs")
        assertEquals(listOf("d0", "d1", "d2"), runs.runs.map { it.key })
        assertEquals(listOf(6_000_000L, 3_000_000L, 4_000_000L), runs.runs.map { it.duration?.micros })
        assertEquals(0, runs.playing)
        assertEquals(6_000_000L, runs.endsAt?.micros)
        assertFalse(runs.live)
        assertTrue("segment/12.m4s" in served && "segment/13" !in served, served)
        assertTrue(served.trimEnd().endsWith("#EXT-X-ENDLIST"), served)
        assertEquals(1, served.lines().count { it.startsWith("#EXT-X-MAP") }, served)
        assertEquals(emptyList(), told, "a run boundary left something out")
        assertEquals(1, stream.asked.count { it == low }, "the playlist was read twice")
        // The variant still changes inside the run.
        assertTrue(switch.request(1))
        assertNotNull(switch.open("https://kite-hls.invalid/segment/11.m4s")).close()
        assertEquals("https://cdn.test/high-11.m4s", stream.asked.last())
    }

    /** An open by a run's key serves that run alone, from its own map, with its numbers and its end (#621). */
    @Test
    fun anAdInAnotherCodecOpensAsARunOfItsOwn() = runTest {
        val stream = stream()
        val switch = switchOver(stream, streamRun = "d1")
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("#EXT-X-MEDIA-SEQUENCE:13\n" in served && "#EXT-X-DISCONTINUITY-SEQUENCE:1\n" in served, served)
        assertEquals(listOf("https://kite-hls.invalid/segment/13.m4s"), served.lines().filter { it.startsWith("https://") })
        assertFalse("#EXT-X-DISCONTINUITY\n" in served, served)
        assertTrue(served.trimEnd().endsWith("#EXT-X-ENDLIST"), served)
        val init = Regex("URI=\"([^\"]+)\"").find(served.lines().single { it.startsWith("#EXT-X-MAP") })!!.groupValues[1]
        assertContentEquals(hevc, assertNotNull(switch.open(init)).bytes(), "the run's own map was not served")
        assertContentEquals(stream.files.getValue("https://cdn.test/ad-0.m4s"), assertNotNull(switch.open("https://kite-hls.invalid/segment/13.m4s")).bytes())
        val runs = assertNotNull(switch.runs())
        assertEquals(1, runs.playing)
        assertEquals(3_000_000L, runs.endsAt?.micros)
    }

    /** The run after the advertisement plays under the stream's map again, and moves between variants (#621). */
    @Test
    fun theRunAfterAnAdMovesBetweenVariants() = runTest {
        val stream = stream()
        val switch = switchOver(stream, streamRun = "d2")
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("#EXT-X-MEDIA-SEQUENCE:14\n" in served && "#EXT-X-DISCONTINUITY-SEQUENCE:2\n" in served, served)
        assertEquals(2, assertNotNull(switch.runs()).playing)
        assertTrue(switch.request(1), "the stream could not move inside the run")
        assertNotNull(switch.open("https://kite-hls.invalid/segment/15.m4s")).close()
        assertEquals("https://cdn.test/high-14.m4s", stream.asked.last())
        // A key the stream does not list opens its first run.
        assertEquals(0, assertNotNull(switchOver(stream(), streamRun = "d9").also { it.open(HlsVariantSwitch.PLAYLIST)?.close() }.runs()).playing)
    }

    /**
     * Each rendition playlist FFmpeg reads as the server sends it is cut at the same numbers as the
     * variant's, and read once (#621).
     */
    @Test
    fun aSubtitlePlaylistIsCutWithTheVariantAndReadOnce() = runTest {
        val stream = stream()
        stream[subs] = "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:4\n" +
            "#EXTINF:6.0,\nsubs-a.vtt\n#EXT-X-DISCONTINUITY\n#EXTINF:3.0,\nsubs-ad.vtt\n#EXT-X-DISCONTINUITY\n#EXTINF:4.0,\nsubs-b.vtt\n#EXT-X-ENDLIST\n"
        val switch = switchOver(stream, streamRun = "d2", passThrough = setOf(subs))
        assertTrue(switch.passesThrough(subs))
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        val cut = assertNotNull(switch.passThrough(subs) { error("the plan's copy was not used") }).text()
        assertEquals(
            "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:6\n#EXT-X-DISCONTINUITY-SEQUENCE:2\n#EXTINF:4.0,\nsubs-b.vtt\n#EXT-X-ENDLIST\n",
            cut,
        )
        assertEquals(1, stream.asked.count { it == subs })
    }

    /**
     * An audio rendition whose advertisement cannot join its first map cuts the stream, though the
     * picture's advertisement could join (#621). Every playlist is cut at the same number.
     */
    @Test
    fun anAudioRenditionWithAnAdMapIsCutWithTheVariant() = runTest {
        val stream = stream(adInit = avcInit(2, 30_000, sps = 3))
        stream[sound] = withAd("sound", ad = "ad-sound")
        stream.files["https://cdn.test/sound-init.mp4"] = Mp4Bytes.init(1, 48_000, "soun", Mp4Bytes.mp4a(channels = 2))
        stream.files["https://cdn.test/ad-sound-init.mp4"] = Mp4Bytes.init(1, 48_000, "soun", Mp4Bytes.mp4a(channels = 6))
        val switch = switchOver(stream, passThrough = setOf(sound))
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals(listOf("d0", "d1", "d2"), assertNotNull(switch.runs(), "the sound did not cut the stream").runs.map { it.key })
        assertFalse("segment/13" in served, served)
        val audio = assertNotNull(switch.passThrough(sound) { null }).text()
        assertEquals(listOf("sound-10.m4s", "sound-11.m4s", "sound-12.m4s"), audio.lines().filter { it.endsWith(".m4s") })
        // The same stream with a sound that joins is one run, served whole.
        val joined = stream(adInit = avcInit(2, 30_000, sps = 3))
        joined[sound] = withAd("sound", ad = "sound")
        joined.files["https://cdn.test/sound-init.mp4"] = Mp4Bytes.init(1, 48_000, "soun", Mp4Bytes.mp4a(channels = 2))
        val whole = switchOver(joined, passThrough = setOf(sound))
        assertTrue("segment/13" in assertNotNull(whole.open(HlsVariantSwitch.PLAYLIST)).text())
        assertNull(whole.runs())
    }

    /**
     * Playlists that number their discontinuities differently are not cut. The variant's is served
     * up to the map it cannot serve, and the stream is told so, to end with an error (#621).
     */
    @Test
    fun playlistsThatNumberTheirDiscontinuitiesApartAreNotCut() = runTest {
        val stream = stream()
        stream[subs] = "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:6.0,\nsubs-a.vtt\n#EXTINF:3.0,\nsubs-ad.vtt\n#EXTINF:4.0,\nsubs-b.vtt\n#EXT-X-ENDLIST\n"
        var apart = 0
        val told = mutableListOf<String>()
        val switch = switchOver(stream, passThrough = setOf(subs), apart = { apart++ }, leftOut = { address, _ -> told += address })
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertNull(switch.runs())
        assertEquals(1, apart)
        assertTrue("segment/12.m4s" in served && "segment/13" !in served, served)
        assertTrue(served.trimEnd().endsWith("#EXT-X-ENDLIST"), served)
        assertEquals(listOf("https://cdn.test/ad-0.m4s"), told)
        // The subtitles pass whole, as sent.
        assertTrue("subs-b.vtt" in assertNotNull(switch.passThrough(subs) { null }).text())

        val ledger = HlsLedger("https://cdn.test/master.m3u8")
        assertNull(ledger.failureAtEnd())
        ledger.apart()
        val failure = assertNotNull(ledger.failureAtEnd())
        assertTrue("number their discontinuities differently" in failure.message.orEmpty(), failure.message)
    }

    /** A window states the map and key in force at its first segment, every byte range's offset, and keeps no start tag (#621). */
    @Test
    fun aWindowReadsAsTheWholePlaylistReadsAtItsSegments() {
        val text = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-START:TIME-OFFSET=1\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:5\n" +
            "#EXT-X-KEY:METHOD=AES-128,URI=\"k1\"\n#EXT-X-MAP:URI=\"a.mp4\",BYTERANGE=\"10@0\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"k2\"\n" +
            "#EXTINF:2,\n#EXT-X-BYTERANGE:100@10\nall.mp4\n#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:02Z\n#EXTINF:2,\n#EXT-X-BYTERANGE:100\nall.mp4\n" +
            "#EXT-X-DISCONTINUITY\n#EXTINF:2,\n#EXT-X-BYTERANGE:50\nall.mp4\n#EXT-X-ENDLIST\n"
        assertEquals(
            "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-DISCONTINUITY-SEQUENCE:1\n" +
                "#EXT-X-KEY:METHOD=AES-128,URI=\"k1\"\n#EXT-X-MAP:URI=\"a.mp4\",BYTERANGE=\"10@0\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"k2\"\n" +
                "#EXTINF:2,\n#EXT-X-BYTERANGE:50@210\nall.mp4\n#EXT-X-ENDLIST\n",
            hlsWindow(text, 1L..1L),
        )
        val first = assertNotNull(hlsWindow(text, 0L..0L))
        assertTrue(first.startsWith("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-START:TIME-OFFSET=1\n#EXT-X-MEDIA-SEQUENCE:5\n"), first)
        assertTrue("#EXT-X-BYTERANGE:100@110\nall.mp4\n" in first && "#EXT-X-PROGRAM-DATE-TIME" in first, first)
        assertNull(hlsWindow(text, 4L..9L), "a window with no segment")
    }
}
