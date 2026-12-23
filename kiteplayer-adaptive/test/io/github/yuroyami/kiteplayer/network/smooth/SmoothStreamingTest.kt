package io.github.yuroyami.kiteplayer.network.smooth

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.network.dash.DashDoor
import io.github.yuroyami.kiteplayer.network.dash.DashUrlPolicy
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.box
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.fullBox
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.u32
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Smooth Streaming reader (#700): the client manifest read in Kotlin, an initialization written
 * from each level's `CodecPrivateData`, and each fragment served with the start the manifest gives
 * it as its decode time.
 */
class SmoothStreamingTest {

    private val sps = "6742c00dda05067e7c0440000003004000000f03c50aa8"
    private val pps = "68ce3c80"

    private fun manifest(chunks: String, extra: String = "", audio: Boolean = true): String = """<?xml version="1.0" encoding="utf-8"?>
        <SmoothStreamingMedia MajorVersion="2" MinorVersion="0" Duration="40213333"$extra>
          <StreamIndex Type="video" QualityLevels="1" Chunks="2" Url="QualityLevels({bitrate})/Fragments(video={start time})">
            <QualityLevel Index="0" Bitrate="300000" FourCC="H264" MaxWidth="320" MaxHeight="180" CodecPrivateData="00000001${sps}00000001$pps" />
            $chunks
          </StreamIndex>
          ${if (audio) """<StreamIndex Type="audio" Language="fra" QualityLevels="1" Chunks="1" Url="QualityLevels({bitrate})/Fragments(audio={start time})">
            <QualityLevel Index="0" Bitrate="96000" FourCC="AACL" SamplingRate="48000" Channels="2" BitsPerSample="16" PacketSize="4" AudioTag="255" CodecPrivateData="1190" />
            <c t="0" d="40000000" />
          </StreamIndex>""" else ""}
        </SmoothStreamingMedia>
    """.trimIndent()

    @Test
    fun fragmentStartsFollowTheLengthsAndRepeatsTheManifestStates() {
        val parsed = SmoothManifestParser.parse(manifest("""<c t="100" d="10" r="3" /><c d="20" /><c t="200" /><c t="210" />"""))
        val chunks = parsed.streams[0].chunks
        assertEquals(listOf(100L, 110L, 120L, 130L, 200L, 210L), chunks.map { it.start })
        // A fragment with no length lasts until the next start, and the last one until the manifest's end.
        assertEquals(listOf(10L, 10L, 10L, 20L, 10L, 40213333L - 210L), chunks.map { it.duration })
        assertEquals("fra", parsed.streams[1].language)
        assertEquals(10_000_000L, parsed.streams[1].timescale)
    }

    @Test
    fun anInitializationIsWrittenFromTheCodecPrivateData() {
        val parsed = SmoothManifestParser.parse(manifest("""<c t="0" d="20000000" />"""))
        val video = assertNotNull(SmoothInit.describe(parsed.streams[0], parsed.streams[0].levels[0]))
        assertEquals("avc1.42c00d", video.codecs)
        val track = Fmp4.tracks(video.init).single()
        assertEquals(SmoothInit.TRACK_ID, track.id)
        assertEquals(10_000_000L, track.timescale)
        assertEquals("vide", track.handler)
        assertEquals("avc1", track.sampleEntry)
        // The parameter sets travel in band, so the configuration that holds them reads back.
        assertNotNull(Fmp4Rewrite.inBandParameterSets(track, track))

        val audio = assertNotNull(SmoothInit.describe(parsed.streams[1], parsed.streams[1].levels[0]))
        assertEquals("mp4a.40.2", audio.codecs)
        val sound = Fmp4.tracks(audio.init).single()
        assertEquals("soun", sound.handler)
        assertEquals("mp4a", sound.sampleEntry)
        assertTrue(Fmp4Rewrite.joins(sound, Fmp4.tracks(Mp4Bytes.init(1, 10_000_000, "soun", "mp4a", entry = Mp4Bytes.mp4a())).single()))
    }

    @Test
    fun eachFragmentStatesTheStartTheManifestGivesIt() = runTest {
        // The first fragment states no time at all, and the second a time that is not its own.
        val fragments = mapOf(
            "https://cdn.test/show.ism/QualityLevels(300000)/Fragments(video=213333)" to smoothFragment(tfdt = null),
            "https://cdn.test/show.ism/QualityLevels(300000)/Fragments(video=20213333)" to smoothFragment(tfdt = 5),
        )
        val asked = mutableListOf<String>()
        val reader = assertNotNull(door(Found(manifest("""<c t="213333" d="20000000" /><c d="20000000" />""").encodeToByteArray(), "https://cdn.test/show.ism/Manifest", null), fragments, asked))
        val master = readAll(reader).decodeToString()
        val variant = master.lines().first { it.isNotBlank() && !it.startsWith("#") }
        val playlist = readAll(assertNotNull(reader.openRelated(variant))).decodeToString()
        val init = playlist.lines().first { it.startsWith("#EXT-X-MAP") }.substringAfter("URI=\"").substringBefore('"')
        val track = Fmp4.tracks(readAll(assertNotNull(reader.openRelated(init)))).single()
        val segments = playlist.lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, segments.size, playlist)
        val starts = segments.map { address ->
            val bytes = readAll(assertNotNull(reader.openRelated(address)))
            Fmp4.samples(bytes, track).first().decodeTime
        }
        assertEquals(listOf(213333L, 20213333L).map { Fmp4Rewrite.micros(it, 10_000_000) }, starts.map { Fmp4Rewrite.micros(it, track.timescale) })
        assertEquals(fragments.keys.toList(), asked, "each fragment is read from the address the manifest's template gives it")
        reader.close()
    }

    @Test
    fun aManifestIsRecognisedByItsPathItsTypeOrItsRootElement() = runTest {
        val bytes = manifest("""<c t="0" d="20000000" />""").encodeToByteArray()
        assertNotNull(door(Found(bytes, "https://cdn.test/show.isml/Manifest", "text/xml"), emptyMap()))
        assertNotNull(door(Found(bytes, "https://cdn.test/play?id=7", SmoothDetection.MEDIA_TYPE), emptyMap()))
        val sniffed = Found(bytes, "https://cdn.test/play?id=7", "text/xml")
        assertNotNull(door(sniffed, emptyMap()))
        assertEquals(1, sniffed.peeks)
        assertNull(door(Found("<html/>".encodeToByteArray(), "https://cdn.test/page", "text/html"), emptyMap()))
    }

    @Test
    fun aManifestWithAProtectionHeaderIsRefusedWithTheTypedError() = runTest {
        val protected = manifest("""<c t="0" d="20000000" />""").replace(
            "<StreamIndex Type=\"video\"",
            """<Protection><ProtectionHeader SystemID="{9A04F079-9840-4286-AB92-E65BE0885F95}">AAAA</ProtectionHeader></Protection><StreamIndex Type="video"""",
        )
        val refused = assertFailsWith<PlaybackException> {
            door(Found(protected.encodeToByteArray(), "https://cdn.test/show.ism/Manifest", null), emptyMap())
        }
        val error = assertIs<PlaybackError.DrmUnsupported>(refused.error)
        assertEquals("PlayReady", error.system)
    }

    @Test
    fun aLiveManifestIsFetchedAgainAndItsWindowMovesWithAContinuousSequence() = runTest {
        fun live(from: Int, until: Int, isLive: Boolean = true) = SmoothManifestParser.parse(
            manifest(
                (from until until).joinToString("") { """<c t="${it * 20_000_000L}" d="20000000" />""" },
                extra = """ IsLive="${if (isLive) "TRUE" else "FALSE"}" DVRWindowLength="60000000"""",
                audio = false,
            ),
        )
        var now = 0L
        val fetched = ArrayDeque(listOf(live(1, 5), live(2, 6, isLive = false)))
        val first = live(0, 4)
        val reader = SmoothHlsMediaIo(
            presentation = SmoothHls.presentation(first, "https://cdn.test/live.isml/Manifest"),
            manifest = first,
            manifestUrl = "https://cdn.test/live.isml/Manifest",
            policy = DashUrlPolicy.Default,
            open = { error("no fragment is read") },
            refetch = { fetched.removeFirst() },
            nowMicros = { now },
        )
        val variant = readAll(reader).decodeToString().lines().first { it.isNotBlank() && !it.startsWith("#") }
        suspend fun playlist() = readAll(assertNotNull(reader.openRelated(variant))).decodeToString()

        // The window of six seconds keeps three of the four fragments listed.
        val opening = playlist()
        assertEquals(listOf("20000000", "40000000", "60000000"), starts(opening))
        assertTrue("#EXT-X-ENDLIST" !in opening)
        assertEquals(2, fetched.size, "the manifest was fetched again before a fragment's length passed")

        now = 2_000_000
        val moved = playlist()
        assertEquals(listOf("40000000", "60000000", "80000000"), starts(moved))
        assertEquals(sequence(opening) + 1, sequence(moved), "the media sequence follows the fragments, not the manifest's count")

        now = 4_000_000
        val ended = playlist()
        assertTrue("#EXT-X-ENDLIST" in ended, "a manifest that is no longer live ends the playlist:\n$ended")
        // It lists every fragment it keeps, and each one keeps the number it had.
        assertEquals(listOf("40000000", "60000000", "80000000", "100000000"), starts(ended))
        assertEquals(sequence(moved), sequence(ended))
    }

    @Test
    fun aLiveManifestThatStaysAwayIsToldOnce() = runTest {
        val url = "https://cdn.test/live.isml/Manifest"
        val first = SmoothManifestParser.parse(manifest("""<c t="0" d="20000000" />""", extra = """ IsLive="TRUE"""", audio = false))
        var now = 0L
        val reader = SmoothHlsMediaIo(
            SmoothHls.presentation(first, url), first, url, DashUrlPolicy.Default,
            open = { error("no fragment is read") }, refetch = { error("503 Service Unavailable") }, nowMicros = { now },
        )
        val warnings = mutableListOf<PlaybackWarning>()
        reader.setWarningSink { warnings += it }
        val variant = readAll(reader).decodeToString().lines().first { it.isNotBlank() && !it.startsWith("#") }
        repeat(4) {
            now += 2_000_000
            readAll(assertNotNull(reader.openRelated(variant)))
        }
        assertTrue("503" in assertIs<PlaybackWarning.SegmentSkipped>(warnings.single()).detail)
    }

    private fun starts(playlist: String): List<String> =
        playlist.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringAfterLast('/').removeSuffix(".m4s") }

    private fun sequence(playlist: String): Long =
        playlist.lines().first { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }.substringAfter(':').toLong()

    /**
     * A fragment as a Smooth Streaming server sends one: a `moof` with no `tfdt` unless [tfdt] is
     * given, two samples of 1,000,000 ticks, and a `tfxd` box that the reader leaves alone.
     */
    private fun smoothFragment(tfdt: Long?): ByteArray {
        val tfhd = fullBox("tfhd", 0, 0, u32(1))
        val time = tfdt?.let { fullBox("tfdt", 1, 0, Mp4Bytes.u64(it)) } ?: ByteArray(0)
        val tfxd = box("uuid", ByteArray(16) + byteArrayOf(1, 0, 0, 0) + Mp4Bytes.u64(999) + Mp4Bytes.u64(2_000_000))
        fun moof(offset: Long) = box(
            "moof",
            fullBox("mfhd", 0, 0, u32(1)) + box(
                "traf",
                tfhd + time + fullBox("trun", 0, 0x701, u32(2) + u32(offset) + u32(1_000_000) + u32(2) + u32(0) + u32(1_000_000) + u32(2) + u32(Fmp4.NON_SYNC)) + tfxd,
            ),
        )
        val size = moof(0).size
        return moof(size + 8L) + box("mdat", byteArrayOf(0, 1, 0, 2))
    }

    private suspend fun door(found: Found, fragments: Map<String, ByteArray>, asked: MutableList<String> = mutableListOf()): MediaIo? =
        DashDoor.readerIfManifest(
            io = found,
            peek = found::peek,
            open = { url ->
                asked += url
                Found(fragments[url] ?: error("$url is not a fragment of the test"), url, "video/mp4")
            },
            dateOf = { null },
        )

    private suspend fun readAll(io: MediaIo): ByteArray {
        val out = ArrayList<Byte>()
        val buffer = ByteArray(4096)
        while (true) {
            val count = io.read(buffer, 0, buffer.size)
            if (count < 0) break
            for (i in 0 until count) out += buffer[i]
        }
        return out.toByteArray()
    }

    /** A reader with an address and a type, as a transport hands the door one. */
    private class Found(private val bytes: ByteArray, override val location: String, override val contentType: String?) : MediaIo {
        private var position = 0
        var peeks = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        fun peek(count: Int): ByteArray {
            peeks++
            return bytes.copyOf(minOf(count, bytes.size))
        }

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
