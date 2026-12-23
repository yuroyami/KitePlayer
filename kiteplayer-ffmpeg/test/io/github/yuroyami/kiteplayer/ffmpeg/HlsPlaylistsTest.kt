package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.VariantFit
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.network.HlsVariant
import io.github.yuroyami.kiteplayer.network.chooseHlsVariant
import io.github.yuroyami.kiteplayer.network.hlsDrmRefusal
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recognising an HLS playlist, and choosing a variant by the decoders this build of FFmpeg has. */
class HlsPlaylistsTest {

    @Test
    fun aPlaylistIsRecognisedByHintTypeOrExtension() {
        assertTrue(looksLikeHls("hls", null, null))
        assertTrue(looksLikeHls(null, "application/vnd.apple.mpegurl", "https://cdn.test/play"))
        assertTrue(looksLikeHls(null, "Application/X-MpegURL; charset=UTF-8", null))
        assertTrue(looksLikeHls(null, null, "https://cdn.test/live/index.m3u8?token=a.b"))
        assertTrue(looksLikeHls(null, null, "https://cdn.test/radio.M3U#top"))
        assertFalse(looksLikeHls(null, "video/mp4", "https://cdn.test/movie.mp4"))
        assertFalse(looksLikeHls(null, null, "https://cdn.test/m3u8/movie.mp4"))
        // A format hint names the format, so an HLS-looking address does not override it.
        assertFalse(looksLikeHls("mpegts", null, "https://cdn.test/index.m3u8"))
    }

    @Test
    fun aPlaylistIsRecognisedByItsFirstBytes() {
        assertTrue(startsLikeHls("#EXTM3U\n#EXT-X-VERSION:3\n".encodeToByteArray()))
        assertTrue(startsLikeHls("﻿#EXTM3U\r\n#EXT-X-TARGETDURATION:2".encodeToByteArray()))
        assertTrue(startsLikeHls(" \r\n\t#EXTM3U".encodeToByteArray()))
        // Only the first bytes a reader gave count, however large the buffer.
        assertFalse(startsLikeHls("#EXTM3U".encodeToByteArray().copyOf(32), length = 6))
        assertFalse(startsLikeHls("#EXTM3".encodeToByteArray()))
        assertFalse(startsLikeHls("WEBVTT\n\n00:00.000 --> 00:01.000\n".encodeToByteArray()))
        assertFalse(startsLikeHls("#EXTINF:2.0,\nseg-0.ts\n".encodeToByteArray()))
        assertFalse(startsLikeHls("<?xml version=\"1.0\"?><MPD/>".encodeToByteArray()))
        // The start of an MP4 file: a box size, then ftyp.
        assertFalse(startsLikeHls(byteArrayOf(0, 0, 0, 0x20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6f, 0x6d)))
        assertFalse(startsLikeHls(ByteArray(0)))
    }

    /**
     * A master that offers each quality with AAC and with E-AC-3 plays the AAC copy where no E-AC-3
     * decoder exists, rather than the picture in silence (#625).
     */
    @Test
    fun aVariantWhoseCodecsDecodeWinsOverOneThatDoesNot() {
        val variants = listOf(360, 720, 1080).flatMapIndexed { tier, height ->
            listOf(
                HlsVariant(tier * 4, tier * 4 + 1, parseHlsAttributes("BANDWIDTH=${(tier + 1) * 2_000_000},RESOLUTION=${height * 16 / 9}x$height,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"aac\"")),
                HlsVariant(tier * 4 + 2, tier * 4 + 3, parseHlsAttributes("BANDWIDTH=${(tier + 1) * 2_000_000 + 400_000},RESOLUTION=${height * 16 / 9}x$height,CODECS=\"avc1.640028,ec-3\",AUDIO=\"ec3\"")),
            )
        }
        val noEac3: (String) -> Boolean = { ffmpegDecoderForCodec(it) != "eac3" }
        assertEquals(8, chooseHlsVariant(variants, null, null, decodable = noEac3).tagLine)
        // With every decoder, the E-AC-3 copy has the highest bitrate.
        assertEquals(10, chooseHlsVariant(variants, null, null).tagLine)
        // An AV1 tier above the H.264 ones is left where AV1 does not decode.
        val av1 = HlsVariant(20, 21, parseHlsAttributes("BANDWIDTH=9000000,RESOLUTION=3840x2160,CODECS=\"av01.0.12M.10,mp4a.40.2\""))
        assertEquals(8, chooseHlsVariant(variants + av1, null, null, decodable = { it.startsWith("av01").not() && noEac3(it) }).tagLine)
        // When no variant decodes, the choice goes on as before rather than play nothing.
        assertEquals(10, chooseHlsVariant(variants, null, null, decodable = { false }).tagLine)
    }

    @Test
    fun codecNamesMapOntoFFmpegsDecoders() {
        assertEquals("h264", ffmpegDecoderForCodec("avc1.640028"))
        assertEquals("hevc", ffmpegDecoderForCodec("hvc1.2.4.L153.B0"))
        assertEquals("av1", ffmpegDecoderForCodec("av01.0.12M.10"))
        assertEquals("vp9", ffmpegDecoderForCodec("vp09.00.40.08"))
        assertEquals("aac", ffmpegDecoderForCodec("mp4a.40.2"))
        assertEquals("mp3", ffmpegDecoderForCodec("mp4a.40.34"))
        assertEquals("eac3", ffmpegDecoderForCodec("ec-3"))
        assertEquals("ac3", ffmpegDecoderForCodec("AC-3"))
        assertEquals("opus", ffmpegDecoderForCodec("Opus"))
        assertEquals(null, ffmpegDecoderForCodec("stpp.ttml.im1t"))
        assertEquals(null, ffmpegDecoderForCodec("wvtt"))
    }

    @Test
    fun aFitCapsByTheSmallestSizeThatFillsItsArea() {
        val sizes = listOf(VideoSize(1280, 720), VideoSize(2560, 1440), VideoSize(3840, 2160))
        assertEquals(2560L * 1440, VariantFit(drawnWidth = 1920, drawnHeight = 1080).pixelCap(sizes))
        // An encoder's rounding to a multiple of 16 does not push the cap a rung up.
        assertEquals(1280L * 720, VariantFit(drawnWidth = 1300, drawnHeight = 732).pixelCap(sizes))
        assertNull(VariantFit(drawnWidth = 5000, drawnHeight = 3000).pixelCap(sizes))
        assertNull(VariantFit(drawnHeight = 1080).pixelCap(sizes))
    }

    /** Which key lines are protection a player refuses, and which are keys it reads (#624). */
    @Test
    fun aDrmKeyIsRefusedAndAClearKeyIsRead() {
        fun refused(line: String) = hlsDrmRefusal("#EXTM3U\n$line\n", "x")?.error as? io.github.yuroyami.kiteplayer.PlaybackError.DrmUnsupported
        assertEquals(null, refused("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.test/key\""))
        assertEquals(null, refused("#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\",KEYFORMAT=\"identity\""))
        assertEquals(null, refused("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"https://cdn.test/key\""))
        assertEquals(null, refused("#EXT-X-KEY:METHOD=NONE"))
        assertEquals("PlayReady", refused("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"data:x\",KEYFORMAT=\"com.microsoft.playready\"")?.system)
        assertEquals("FairPlay", refused("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://k\"")?.system)
        assertEquals("SAMPLE-AES-CTR", refused("#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"https://k\"")?.system)
    }

}
