package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Sample
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tracks and the ladder of a stream run, which every Period of the run decides, not only its
 * first (#1018).
 */
class DashRunTracksTest {

    private val mpd = "https://cdn.test/vod/movie.mpd"

    private fun parse(xml: String) = DashManifestParser.parse(xml, mpd, DashUrlPolicy.Default)

    private fun video(prefix: String, bandwidths: List<Int>) =
        """<AdaptationSet id="v" contentType="video" mimeType="video/mp4">""" +
            """<SegmentTemplate media="$prefix-v-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="$prefix-v-${'$'}RepresentationID${'$'}.mp4" timescale="1000" duration="2000"/>""" +
            bandwidths.joinToString("") { """<Representation id="$it" codecs="avc1.64001f" bandwidth="$it" width="1280" height="720"/>""" } +
            "</AdaptationSet>"

    private fun audio(prefix: String, lang: String) =
        """<AdaptationSet id="a-$prefix-$lang" contentType="audio" mimeType="audio/mp4" lang="$lang">""" +
            """<SegmentTemplate media="$prefix-a-$lang-${'$'}Number${'$'}.m4s" initialization="$prefix-a-$lang.mp4" timescale="1000" duration="2000"/>""" +
            """<Representation id="$lang" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000">""" +
            """<AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="2"/>""" +
            "</Representation></AdaptationSet>"

    private fun manifest(vararg periods: String) = parse(
        """<MPD type="static" mediaPresentationDuration="PT${periods.size * 10}S">""" +
            periods.withIndex().joinToString("") { (index, sets) -> """<Period id="p$index" start="PT${index * 10}S" duration="PT10S">$sets</Period>""" } +
            "</MPD>",
    )

    /** The reader the door makes for [manifest], which reads no segment while it writes playlists. */
    private suspend fun reader(manifest: DashManifest): DashHlsMediaIo {
        val transport = DashTransport(
            open = { url -> error("no request expected: $url") },
            fetch = { url, _, _ -> error("no request expected: $url") },
            refetch = { url -> error("no refetch expected: $url") },
            bitsPerSecond = { null },
        )
        return DashDoor.route(mpd, manifest, DashUrlPolicy.Default, Long.MAX_VALUE).reader(transport) as DashHlsMediaIo
    }

    private suspend fun MediaIo.text(): String {
        val out = StringBuilder()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            out.append(buffer.copyOf(count).decodeToString())
        }
        return out.toString()
    }

    private fun languages(master: String): List<String> = master.lines().filter { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
        .map { line -> Regex("LANGUAGE=\"([^\"]*)\"").find(line)?.groupValues?.get(1).orEmpty() }

    private fun uriOf(master: String, lang: String): String = master.lines()
        .single { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") && "LANGUAGE=\"$lang\"" in it }
        .let { line -> Regex("URI=\"([^\"]*)\"").find(line)!!.groupValues[1] }

    private fun variants(master: String): List<String> = master.lines().filter { it.startsWith("https://") }

    private fun segments(playlist: String): List<String> = playlist.lines().filter { it.startsWith("https://") && !it.endsWith("/init") }

    /**
     * A one-language pre-roll in the programme's codec joins the programme's run, and the run lists
     * the programme's three languages and its whole ladder. The pre-roll's one sound plays under
     * each language, and its one picture under each rung.
     */
    @Test
    fun aOneLanguagePreRollBeforeAThreeLanguageProgrammeListsThreeLanguages() = runTest {
        val manifest = manifest(
            video("ad", listOf(800_000)) + audio("ad", "en"),
            video("show", listOf(400_000, 1_200_000, 3_000_000)) + audio("show", "en") + audio("show", "fr") + audio("show", "de"),
        )
        val io = reader(manifest)
        val master = io.text()
        assertEquals(listOf("de", "en", "fr"), languages(master).sorted(), master)
        assertEquals(3, variants(master).size, "the programme's whole ladder: $master")
        assertNull(io.runs(), "one stream run, so no reopen")

        val french = segments(io.openRelated(uriOf(master, "fr"))!!.text())
        assertEquals(10, french.size, "five segments of each Period: $french")
        assertTrue(french.take(5).all { "/p0/" in it } && french.drop(5).all { "/p10000000/" in it }, french.toString())
        val top = segments(io.openRelated(variants(master).last())!!.text())
        assertEquals(10, top.size, "the top rung plays the pre-roll's one picture: $top")
    }

    /**
     * A Period with no sound between two with sound is a stream run of its own, so the picture
     * plays through all three and the sound plays around it, with no silent gap in one sound
     * playlist that FFmpeg would read as the end of the sound.
     */
    @Test
    fun aPeriodWithNoSoundBetweenTwoWithSoundPlaysThePictureThroughAndTheSoundAroundIt() = runTest {
        val manifest = manifest(
            video("a", listOf(800_000)) + audio("a", "en"),
            video("b", listOf(800_000)),
            video("c", listOf(800_000)) + audio("c", "en"),
        )
        val keys = listOf("p0", "p10000000", "p20000000")
        val first = reader(manifest)
        val runs = assertNotNull(first.runs() ?: run { first.text(); first.runs() }, "three stream runs")
        assertEquals(keys, runs.runs.map { it.key })

        val pictures = mutableListOf<String>()
        for ((index, key) in keys.withIndex()) {
            val io = reader(manifest)
            if (index > 0) assertTrue(io.startAt(key), key)
            val master = io.text()
            val picture = segments(io.openRelated(variants(master).single())!!.text())
            assertTrue(picture.isNotEmpty() && picture.all { "/$key/" in it }, "$key: $picture")
            pictures += picture
            val sound = languages(master)
            if (index == 1) {
                assertTrue(sound.isEmpty(), "the Period with no sound offers none: $master")
            } else {
                val heard = segments(io.openRelated(uriOf(master, "en"))!!.text())
                assertEquals(5, heard.size, "$key: $heard")
                assertTrue(heard.all { "/$key/" in it }, "$key: $heard")
            }
        }
        assertEquals(15, pictures.size, "the picture plays through every Period")
    }

    /**
     * Tracks taken from a later Period keep the timeline of the run's first: the pre-roll starts at
     * zero and the programme, whose media time starts at 90 s, ten seconds in.
     */
    @Test
    fun aRunWhoseTracksComeFromALaterPeriodKeepsTheFirstPeriodsTimeline() = runTest {
        val avc = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1), pps = byteArrayOf(0x68, 1))
        val files = mapOf(
            "ad-init.mp4" to Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avc),
            "ad-1.m4s" to Mp4Bytes.segment(1, 0, listOf(Sample(1000, byteArrayOf(1), 0))),
            "show-init.mp4" to Mp4Bytes.init(1, 90_000, "vide", "avc1", entry = avc),
            "show-45.m4s" to Mp4Bytes.segment(1, 8_100_000, listOf(Sample(90_000, byteArrayOf(2), 0))),
        )
        val manifest = parse(
            """<MPD type="static" mediaPresentationDuration="PT20S">""" +
                """<Period id="ad" start="PT0S" duration="PT10S"><AdaptationSet id="v" contentType="video" mimeType="video/mp4">""" +
                """<SegmentTemplate media="ad-${'$'}Number${'$'}.m4s" initialization="ad-init.mp4" timescale="1000" duration="2000"/>""" +
                """<Representation id="ad" codecs="avc1.64001f" bandwidth="800000"/></AdaptationSet></Period>""" +
                """<Period id="show" start="PT10S" duration="PT10S"><AdaptationSet id="v" contentType="video" mimeType="video/mp4">""" +
                """<SegmentTemplate media="show-${'$'}Number${'$'}.m4s" initialization="show-init.mp4" timescale="90000" duration="180000" startNumber="45" presentationTimeOffset="8100000"/>""" +
                """<Representation id="low" codecs="avc1.64001f" bandwidth="400000"/><Representation id="high" codecs="avc1.64001f" bandwidth="3000000"/>""" +
                "</AdaptationSet></Period></MPD>",
        )
        val transport = DashTransport(
            open = { url -> BytesIo(checkNotNull(files[url.substringAfterLast('/')]) { "no $url" }) },
            fetch = { url, _, _ -> checkNotNull(files[url.substringAfterLast('/')]) { "no $url" } },
            refetch = { url -> error("no refetch expected: $url") },
            bitsPerSecond = { null },
        )
        val io = DashDoor.route(mpd, manifest, DashUrlPolicy.Default, Long.MAX_VALUE).reader(transport)
        val master = io.text()
        assertEquals(2, variants(master).size, "the programme's ladder: $master")
        val playlist = io.openRelated(variants(master).last())!!.text()
        val (ad, show) = segments(playlist).let { it.first() to it.first { address -> "/p10000000/" in address } }
        val init = playlist.lines().first { it.startsWith("#EXT-X-MAP") }.substringAfter("URI=\"").substringBefore('"')
        val base = Fmp4.tracks(io.openRelated(init)!!.readBytes()).single()
        assertEquals(listOf(0L), Fmp4.samples(io.openRelated(ad)!!.readBytes(), base).map { it.decodeTime })
        assertEquals(listOf(10_000L), Fmp4.samples(io.openRelated(show)!!.readBytes(), base).map { it.decodeTime })
    }

    private suspend fun MediaIo.readBytes(): ByteArray {
        val chunks = mutableListOf<ByteArray>()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            chunks += buffer.copyOf(count)
        }
        return chunks.fold(ByteArray(0)) { all, chunk -> all + chunk }
    }

    /** Bytes in memory, seekable, as a segment reader serves them. */
    private class BytesIo(private val bytes: ByteArray) : MediaIo {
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
