package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.network.HlsMaster
import io.github.yuroyami.kiteplayer.network.dash.DashDoor
import io.github.yuroyami.kiteplayer.network.keepOneHlsVariant
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The audio of a DASH presentation with several bit rates steps with the picture (#859). The HLS
 * stand-in pairs each video representation with an audio tier, and the variant switch moves the
 * audio rendition at the same segment as the variant. No FFmpeg runs here.
 */
class HlsAudioTiersTest {

    /** Three video representations and two audio ones, in three segments of two seconds. */
    private fun manifest(highChannels: Int = 2) = """<?xml version="1.0" encoding="utf-8"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT6S" minBufferTime="PT2S">
          <Period id="0" start="PT0S">
            <AdaptationSet id="0" contentType="video" mimeType="video/mp4" codecs="avc1.42c01e">
              <SegmentTemplate timescale="1000" duration="2000" initialization="v-${'$'}RepresentationID${'$'}-init.m4s" media="v-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" startNumber="1"/>
              <Representation id="v1" bandwidth="300000" width="320" height="180"/>
              <Representation id="v2" bandwidth="900000" width="640" height="360"/>
              <Representation id="v3" bandwidth="2000000" width="1280" height="720"/>
            </AdaptationSet>
            <AdaptationSet id="1" contentType="audio" mimeType="audio/mp4" codecs="mp4a.40.2" lang="en" audioSamplingRate="48000">
              <SegmentTemplate timescale="1000" duration="2000" initialization="a-${'$'}RepresentationID${'$'}-init.m4s" media="a-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" startNumber="1"/>
              <Representation id="a1" bandwidth="64000"/>
              <Representation id="a2" bandwidth="128000"><AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="$highChannels"/></Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    private val mpd = "https://cdn.test/show/manifest.mpd"

    /** The files of [manifest]: each video one with its own parameter set, each audio one at its own bit rate. */
    private fun files(highChannels: Int = 2): Map<String, ByteArray> = buildMap {
        put(mpd, manifest(highChannels).encodeToByteArray())
        for (k in 1..3) {
            put("https://cdn.test/show/v-v$k-init.m4s", Mp4Bytes.init(1, 90_000, "vide", Mp4Bytes.avc1(byteArrayOf(0x67, 0x64, 0, k.toByte()), byteArrayOf(0x68, 1))))
            for (n in 1..3) put("https://cdn.test/show/v-v$k-$n.m4s", Mp4Bytes.segment(1, (n - 1) * 180_000L, count = 60, duration = 3_000))
        }
        put("https://cdn.test/show/a-a1-init.m4s", Mp4Bytes.init(1, 48_000, "soun", Mp4Bytes.mp4a(bitRate = 64_000)))
        put("https://cdn.test/show/a-a2-init.m4s", Mp4Bytes.init(1, 48_000, "soun", Mp4Bytes.mp4a(channels = highChannels, bitRate = 128_000)))
        for (k in 1..2) for (n in 1..3) put("https://cdn.test/show/a-a$k-$n.m4s", Mp4Bytes.segment(1, (n - 1) * 96_000L, count = 75, duration = 1_280))
    }

    /** The stand-in of the presentation, its master with the lowest variant kept, and the switch that serves it. */
    private class Opened(val master: String, val kept: HlsMaster, val switch: HlsVariantSwitch, val asked: MutableList<String>)

    private suspend fun open(files: Map<String, ByteArray>): Opened {
        val asked = mutableListOf<String>()
        fun found(url: String): Found? = files[url]?.let { Found(it, url) }
        val manifest = assertNotNull(found(mpd))
        val reader = assertNotNull(
            DashDoor.readerIfManifest(
                io = manifest,
                peek = { manifest.bytes.copyOf(it) },
                open = { url -> asked += url; found(url) },
                dateOf = { null },
            ),
        )
        val master = readPlaylist(reader, "master").decodeToString()
        val base = reader.location ?: mpd
        val kept = assertNotNull(keepOneHlsVariant(master, maxBitrate = null, maxVideoHeight = 200))
        val switch = HlsVariantSwitch(
            addresses = kept.addresses.map { Playlists.resolve(base, it) },
            traits = kept.variants,
            initial = kept.chosen,
            choose = { kept.chosen },
            openAddress = { address -> reader.openRelated(address) },
            renditions = hlsAudioRenditions(master, kept.variants, kept.chosen, base),
        )
        return Opened(master, kept, switch, asked)
    }

    private suspend fun MediaIo.bytes(): ByteArray = readPlaylist(this, "test").also { close() }

    @Test
    fun theAudioOfADashPresentationStepsUpAtTheSameSegmentAsThePicture() = runTest {
        val opened = open(files())
        val master = opened.master
        val kept = opened.kept
        val switch = opened.switch
        val asked = opened.asked
        // The lowest picture pairs with the lowest sound, and the two above it with the highest.
        val groups = master.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") }.map { it.substringAfter("AUDIO=\"").substringBefore('"') }
        assertEquals(listOf("audio-1", "audio-2", "audio-2"), groups, master)
        assertEquals(0, kept.chosen)
        val served = switch.served(kept.servedFrom(HlsVariantSwitch.PLAYLIST))
        val rendition = served.lines().single { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
        assertTrue("URI=\"https://kite-hls.invalid/audio/0/variant.m3u8\"" in rendition, "the sound is served by the switch: $served")

        // FFmpeg reads both playlists at the open, then the first segment of each.
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        val audio = assertNotNull(switch.open("https://kite-hls.invalid/audio/0/variant.m3u8")).bytes().decodeToString()
        assertTrue("https://kite-hls.invalid/audio/0/segment/1.m4s" in audio, audio)
        val firstInit = files().getValue("https://cdn.test/show/a-a1-init.m4s")
        val map = audio.lines().single { it.startsWith("#EXT-X-MAP:") }.substringAfter("URI=\"").substringBefore('"')
        assertTrue(map.startsWith("https://kite-hls.invalid/audio/0/init"), map)
        assertEquals(firstInit.toList(), assertNotNull(switch.open(map)).bytes().toList())
        assertNotNull(switch.open("https://kite-hls.invalid/segment/1.m4s")).close()
        assertNotNull(switch.open("https://kite-hls.invalid/audio/0/segment/1.m4s")).close()
        assertTrue("https://cdn.test/show/a-a1-1.m4s" in asked && "https://cdn.test/show/v-v1-1.m4s" in asked, "$asked")

        // A step up to the top picture moves the sound to the highest tier from the next segment.
        assertTrue(switch.request(2), "the sound tiers join in place")
        asked.clear()
        assertNotNull(switch.open("https://kite-hls.invalid/segment/2.m4s")).close()
        val second = assertNotNull(switch.open("https://kite-hls.invalid/audio/0/segment/2.m4s")).bytes()
        assertEquals(
            listOf("https://cdn.test/show/v-v3-2.m4s", "https://cdn.test/show/a-a2-2.m4s"),
            asked.filter { it.endsWith("-2.m4s") },
            "the picture and the sound of segment 2 came from the top variant and the top tier",
        )
        // Written for the first sound initialization, at the second segment's time.
        val track = Fmp4.tracks(firstInit).single()
        assertEquals(96_000L, Fmp4.fragments(second, track).first().samples.first().decodeTime)

        // A step down to the middle picture keeps the tier it shares with the top one.
        assertTrue(switch.request(1))
        asked.clear()
        assertNotNull(switch.open("https://kite-hls.invalid/audio/0/segment/3.m4s")).close()
        assertEquals(listOf("https://cdn.test/show/a-a2-3.m4s"), asked.filter { it.endsWith(".m4s") }, "the sound stayed on the top tier")
    }

    /**
     * A tier whose sound a decoder set up for the first one cannot take, here six channels after
     * two, makes the step refuse, so the engine opens the stream again for it.
     */
    @Test
    fun aStepToATierThatCannotJoinIsRefused() = runTest {
        val opened = open(files(highChannels = 6))
        val switch = opened.switch
        val asked = opened.asked
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertNotNull(switch.open("https://kite-hls.invalid/audio/0/variant.m3u8")).close()
        assertNotNull(switch.open("https://kite-hls.invalid/audio/0/segment/1.m4s")).close()
        assertFalse(switch.request(2), "six channels cannot follow two in place")
        assertEquals(0, switch.selected)
        asked.clear()
        assertNotNull(switch.open("https://kite-hls.invalid/segment/2.m4s")).close()
        assertNotNull(switch.open("https://kite-hls.invalid/audio/0/segment/2.m4s")).close()
        assertEquals(
            listOf("https://cdn.test/show/v-v1-2.m4s", "https://cdn.test/show/a-a1-2.m4s"),
            asked.filter { it.endsWith("-2.m4s") },
            "the stream goes on as it was",
        )
    }

    /** A rendition that every variant shares stays where FFmpeg found it. */
    @Test
    fun aRenditionEveryVariantSharesIsNotServedByTheSwitch() {
        val master = "#EXTM3U\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aac\",NAME=\"en\",LANGUAGE=\"en\",URI=\"en.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"lo\",NAME=\"en\",LANGUAGE=\"en\",URI=\"en-lo.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"hi\",NAME=\"en\",LANGUAGE=\"en\",URI=\"en-hi.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"hi\",NAME=\"fr\",LANGUAGE=\"fr\",URI=\"fr-hi.m3u8\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"aac\"\nlow.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2,AUDIO=\"aac\"\nhigh.m3u8\n"
        val shared = assertNotNull(keepOneHlsVariant(master, null, null, wanted = 0))
        assertEquals(emptyList(), hlsAudioRenditions(master, shared.variants, 0, "https://cdn.test/a/master.m3u8"))

        val tiered = master.replace("AUDIO=\"aac\"\nlow", "AUDIO=\"lo\"\nlow").replace("AUDIO=\"aac\"\nhigh", "AUDIO=\"hi\"\nhigh")
        val kept = assertNotNull(keepOneHlsVariant(tiered, null, null, wanted = 0))
        val moving = hlsAudioRenditions(tiered, kept.variants, 0, "https://cdn.test/a/master.m3u8").single()
        assertEquals("en-lo.m3u8", moving.written)
        assertEquals(listOf("https://cdn.test/a/en-lo.m3u8", "https://cdn.test/a/en-hi.m3u8"), moving.addresses)
        // From the high group, French has no counterpart in the low one, so a step down cannot keep it.
        val fromHigh = hlsAudioRenditions(tiered, kept.variants, 1, "https://cdn.test/a/master.m3u8")
        assertEquals(listOf(listOf("https://cdn.test/a/en-lo.m3u8", "https://cdn.test/a/en-hi.m3u8"), listOf(null, "https://cdn.test/a/fr-hi.m3u8")), fromHigh.map { it.addresses })
    }

    /** A reader of [bytes] at [location], as a transport hands one over. */
    private class Found(val bytes: ByteArray, override val location: String) : MediaIo {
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

        override fun close() = Unit
    }
}
