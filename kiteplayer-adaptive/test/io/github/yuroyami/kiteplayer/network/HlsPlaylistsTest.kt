package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.VariantFit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The HLS playlist reader (#1006): attributes, keeping one variant of a master, the media
 * playlist the variant switch serves, segment dates and the start a playlist names.
 */
class HlsPlaylistsTest {

    /** The addresses the variant switch of kiteplayer-ffmpeg serves its playlist under. */
    private val servedInit = "https://kite-hls.invalid/init"
    private val servedSegment = "https://kite-hls.invalid/segment/"

    private fun readSwitchablePlaylist(text: String, base: String) =
        io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist(text, base, servedInit, servedSegment)

    private val base = "https://cdn.test/hls/low/index.m3u8"

    private fun vod(name: String, count: Int = 3, seconds: String = "2.000000", extra: String = "") = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        append(extra)
        for (n in 0 until count) append("#EXTINF:$seconds,\n$name-$n.ts\n")
        append("#EXT-X-ENDLIST\n")
    }

    /** 2026-10-07T21:34:00Z in microseconds. */
    private val origin = 1_791_408_840_000_000L

    private val liveBase = "https://cdn.test/live/video.m3u8"

    /** A media playlist from [first], one two second segment each, with a date on the segments [dated] names. */
    private fun playlist(first: Long, count: Int, dated: Map<Long, String>, ended: Boolean = false, discontinuityAt: Long? = null) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        for (sequence in first until first + count) {
            if (sequence == discontinuityAt) append("#EXT-X-DISCONTINUITY\n")
            dated[sequence]?.let { append("#EXT-X-PROGRAM-DATE-TIME:$it\n") }
            append("#EXTINF:2.000,\nsegment-$sequence.ts\n")
        }
        if (ended) append("#EXT-X-ENDLIST\n")
    }

    private fun address(sequence: Long) = "https://cdn.test/live/segment-$sequence.ts"

    @Test
    fun attributesKeepCommasInsideQuotes() {
        val attributes = parseHlsAttributes("BANDWIDTH=1280000,CODECS=\"avc1.4d401f,mp4a.40.2\",RESOLUTION=1280x720,AUDIO=\"aac\"")
        assertEquals("1280000", attributes["BANDWIDTH"])
        assertEquals("avc1.4d401f,mp4a.40.2", attributes["CODECS"])
        assertEquals("1280x720", attributes["RESOLUTION"])
        assertEquals("aac", attributes["AUDIO"])
    }

    @Test
    fun aMediaPlaylistIsNotAMaster() {
        val media = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg-0.ts\n#EXT-X-ENDLIST\n"
        assertNull(keepOneHlsVariant(media, maxBitrate = null, maxVideoHeight = null))
    }

    @Test
    fun theHighestBitrateVariantStaysWithItsOwnRenditionsOnly() {
        val kept = keepOneHlsVariant(MASTER, maxBitrate = null, maxVideoHeight = null)!!.playlist
        assertEquals(
            listOf(
                "#EXTM3U",
                "#EXT-X-VERSION:6",
                "#EXT-X-INDEPENDENT-SEGMENTS",
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"stereo\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"audio/en.m3u8\"",
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"stereo\",NAME=\"Deutsch\",LANGUAGE=\"de\",URI=\"audio/de.m3u8\"",
                "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English\",LANGUAGE=\"en\",URI=\"subs/en.m3u8\"",
                "",
                "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"stereo\",SUBTITLES=\"subs\"",
                "video/1080.m3u8",
                "",
            ),
            kept.split('\n'),
        )
    }

    @Test
    fun limitsChooseTheBestVariantThatFits() {
        assertTrue("video/720.m3u8" in keepOneHlsVariant(MASTER, maxBitrate = 3_000_000, maxVideoHeight = null)!!.playlist)
        assertTrue("video/720.m3u8" in keepOneHlsVariant(MASTER, maxBitrate = null, maxVideoHeight = 720)!!.playlist)
        assertTrue("video/360.m3u8" in keepOneHlsVariant(MASTER, maxBitrate = 900_000, maxVideoHeight = null)!!.playlist)
        // Nothing fits, so the variant with the lowest bitrate plays: the one with a picture.
        val lowest = keepOneHlsVariant(MASTER, maxBitrate = 1_000, maxVideoHeight = null)!!.playlist
        assertTrue("video/360.m3u8" in lowest, lowest)
        // The 5.1 group belongs to the 1080p HDR variant only, so it goes with that variant.
        assertFalse("surround" in lowest)
    }

    @Test
    fun aVariantWithAPictureWinsOverSoundOnlyAndSdrOverHdr() {
        val variants = listOf(
            HlsVariant(0, 1, parseHlsAttributes("BANDWIDTH=9000000,RESOLUTION=1920x1080,VIDEO-RANGE=PQ")),
            HlsVariant(2, 3, parseHlsAttributes("BANDWIDTH=2000000,RESOLUTION=1280x720")),
            HlsVariant(4, 5, parseHlsAttributes("BANDWIDTH=96000,CODECS=\"mp4a.40.2\"")),
            HlsVariant(6, 7, parseHlsAttributes("BANDWIDTH=12000000,RESOLUTION=3840x2160,CODECS=\"dvh1.05.06\"")),
        )
        assertEquals(2, chooseHlsVariant(variants, maxBitrate = null, maxVideoHeight = null).tagLine)
        // Sound only plays when nothing else is offered.
        assertEquals(4, chooseHlsVariant(listOf(variants[2]), maxBitrate = null, maxVideoHeight = null).tagLine)
        // Dolby Vision profile 5 too, and among HDR variants a playable one wins.
        assertEquals(0, chooseHlsVariant(listOf(variants[0], variants[3]), maxBitrate = null, maxVideoHeight = null).tagLine)
    }

    /** An HDR display gets the HDR version of the same picture, and any other the SDR one (#447). */
    @Test
    fun anHdrVariantPlaysWhenTheOutputShowsHdr() {
        val variants = listOf(
            HlsVariant(0, 1, parseHlsAttributes("BANDWIDTH=6000000,RESOLUTION=1920x1080,VIDEO-RANGE=SDR")),
            HlsVariant(2, 3, parseHlsAttributes("BANDWIDTH=8000000,RESOLUTION=1920x1080,VIDEO-RANGE=PQ")),
            HlsVariant(4, 5, parseHlsAttributes("BANDWIDTH=7000000,RESOLUTION=1920x1080,VIDEO-RANGE=HLG")),
        )
        assertEquals(2, chooseHlsVariant(variants, null, null, VariantFit(showsHdr = true)).tagLine)
        assertEquals(0, chooseHlsVariant(variants, null, null, VariantFit(showsHdr = false)).tagLine)
        assertEquals(0, chooseHlsVariant(variants, null, null, fit = null).tagLine)
        // HLG when it is the only HDR on offer.
        assertEquals(4, chooseHlsVariant(listOf(variants[0], variants[2]), null, null, VariantFit(showsHdr = true)).tagLine)
        // An SDR stream on an HDR display still plays.
        assertEquals(0, chooseHlsVariant(listOf(variants[0]), null, null, VariantFit(showsHdr = true)).tagLine)
    }

    private fun master(vararg attributes: String) =
        "#EXTM3U\n" + attributes.withIndex().joinToString("") { (at, text) -> "#EXT-X-STREAM-INF:$text\nv$at.m3u8\n" }

    /** `SCORE` is the order of the service, and counts only when every variant has one (#1709). */
    @Test
    fun theScoreOfTheServiceDecidesInPlaceOfTheBitrate() {
        val scored = master(
            "BANDWIDTH=9000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\",SCORE=2",
            "BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L123\",SCORE=3.5",
            "BANDWIDTH=2000000,RESOLUTION=1280x720,CODECS=\"hvc1.2.4.L93\",SCORE=1",
        )
        val kept = keepOneHlsVariant(scored, null, null)!!
        assertEquals(1, kept.chosen)
        assertEquals(listOf(2.0, 3.5, 1.0), kept.variants.map { it.score })
        // Among those that fit only.
        assertEquals(2, keepOneHlsVariant(scored, null, maxVideoHeight = 720)!!.chosen)
        assertEquals(0, keepOneHlsVariant(scored.replace(",SCORE=1", ""), null, null)!!.chosen)
    }

    /** Dolby Vision or HDR10+ on top of the same picture plays where the output shows HDR (#1709). */
    @Test
    fun theVersionWithDolbyVisionOnTopPlaysOnAnHdrScreen() {
        val both = master(
            "BANDWIDTH=9000000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L123\",VIDEO-RANGE=PQ",
            "BANDWIDTH=8500000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L123\",VIDEO-RANGE=PQ,SUPPLEMENTAL-CODECS=\"dvh1.08.07/db4h\"",
            "BANDWIDTH=3000000,RESOLUTION=1280x720,CODECS=\"hvc1.2.4.L93\",VIDEO-RANGE=PQ,SUPPLEMENTAL-CODECS=\"dvh1.08.07/db4h\"",
        )
        fun chosen(text: String, hdr: Boolean) = keepOneHlsVariant(text, null, null, fit = VariantFit(showsHdr = hdr))!!
        assertEquals(1, chosen(both, hdr = true).chosen)
        assertEquals("dvh1.08.07/db4h", chosen(both, hdr = true).variants[1].supplementalCodecs)
        assertEquals(0, chosen(both, hdr = false).chosen)
        // Never for a smaller picture.
        assertEquals(0, chosen(master(*both.lines().filter { "BANDWIDTH" in it && "=8500000" !in it }.map { it.substringAfter(':') }.toTypedArray()), hdr = true).chosen)
    }

    /** The HLS specification leaves out a variant whose layout has a word the player does not know (#1709). */
    @Test
    fun aLayoutThatNothingKnowsIsLeftOut() {
        val spatial = master(
            "BANDWIDTH=20000000,RESOLUTION=3840x2160,REQ-VIDEO-LAYOUT=\"CH-STEREO/PROJ-SOMETHING\"",
            "BANDWIDTH=12000000,RESOLUTION=3840x2160,REQ-VIDEO-LAYOUT=\"CH-STEREO/PROJ-HEQU,CH-MONO\"",
            "BANDWIDTH=6000000,RESOLUTION=1920x1080,REQ-VIDEO-LAYOUT=\"CH-MONO\"",
        )
        val kept = keepOneHlsVariant(spatial, null, null, wanted = 0)!!
        assertEquals(2, kept.chosen, "the flat picture plays")
        assertEquals(setOf(1, 2), playableHlsVariants(kept.variants))
        assertEquals(1, keepOneHlsVariant(spatial, null, null, wanted = 1)!!.chosen, "a 3D one plays when it is asked for")
        assertFalse("v0.m3u8" in kept.playlist)
    }

    /**
     * A ladder to 2160p plays nothing larger than the smallest variant that fills the view without
     * being scaled up (#447): a 720p view gets 720p, and a 1080p one 1080p.
     */
    @Test
    fun theVariantIsCappedAtTheSmallestOneThatFillsTheView() {
        val ladder = listOf(360, 720, 1080, 1440, 2160).mapIndexed { index, height ->
            HlsVariant(index * 2, index * 2 + 1, parseHlsAttributes("BANDWIDTH=${(index + 1) * 2_000_000},RESOLUTION=${height * 16 / 9}x$height"))
        }
        fun heightFor(width: Int?, height: Int?, maxVideoHeight: Int? = null) =
            chooseHlsVariant(ladder, null, maxVideoHeight, VariantFit(drawnWidth = width, drawnHeight = height)).height
        assertEquals(720, heightFor(1280, 720))
        assertEquals(1080, heightFor(1920, 1080))
        // Between two variants, the larger one, so the picture is never scaled up.
        assertEquals(1080, heightFor(1422, 800))
        // A landscape picture on a portrait phone is drawn as wide as the phone, 1080 by 608.
        assertEquals(720, heightFor(1080, 2400))
        // Larger than every variant, or no view at all, caps nothing.
        assertEquals(2160, heightFor(5000, 3000))
        assertEquals(2160, heightFor(null, null))
        // The application's own cap still applies.
        assertEquals(720, heightFor(1920, 1080, maxVideoHeight = 720))
    }

    @Test
    fun crlfLinesAndAByteOrderMarkAreRead() {
        val master = "﻿#EXTM3U\r\n#EXT-X-STREAM-INF:BANDWIDTH=100\r\nlow.m3u8\r\n#EXT-X-STREAM-INF:BANDWIDTH=200\r\nhigh.m3u8\r\n"
        assertEquals(listOf("#EXTM3U", "#EXT-X-STREAM-INF:BANDWIDTH=200", "high.m3u8", ""), keepOneHlsVariant(master, null, null)!!.playlist.split('\n'))
    }

    @Test
    fun aChosenVariantIsKeptWhatEverTheLimitsSayAndAMissingOneIsIgnored() {
        val all = keepOneHlsVariant(MASTER, maxBitrate = null, maxVideoHeight = null)!!
        val lowestIndex = all.variants.indices.minBy { all.variants[it].bandwidth }
        val chosen = keepOneHlsVariant(MASTER, maxBitrate = null, maxVideoHeight = null, wanted = lowestIndex)!!
        assertEquals(lowestIndex, chosen.chosen)
        assertTrue(all.variants[lowestIndex].attributes.getValue("BANDWIDTH") in chosen.playlist.lines().first { it.startsWith("#EXT-X-STREAM-INF") })
        // An index the playlist does not have falls back to the choice by limits.
        assertEquals(all.chosen, keepOneHlsVariant(MASTER, maxBitrate = null, maxVideoHeight = null, wanted = 99)!!.chosen)
    }

    /**
     * A finished media playlist's EXT-X-START names where it starts (#627): a positive offset from
     * its start, a negative one back from its end. A live playlist, which FFmpeg starts itself, and
     * a playlist with no tag name nothing.
     */
    @Test
    fun aFinishedPlaylistNamesItsStartAndALiveOneLeavesItToFfmpeg() {
        fun playlist(start: String?, ended: Boolean) = buildString {
            append("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-TARGETDURATION:4\n")
            if (start != null) append("#EXT-X-START:$start\n")
            repeat(5) { append("#EXTINF:4.0,\nseg$it.ts\n") }
            if (ended) append("#EXT-X-ENDLIST\n")
        }
        assertEquals(6_500_000L, hlsSuggestedStartUs(playlist("TIME-OFFSET=6.5", ended = true)))
        assertEquals(12_000_000L, hlsSuggestedStartUs(playlist("TIME-OFFSET=-8,PRECISE=YES", ended = true)))
        assertEquals(0L, hlsSuggestedStartUs(playlist("TIME-OFFSET=-60", ended = true)))
        assertEquals(null, hlsSuggestedStartUs(playlist("TIME-OFFSET=6.5", ended = false)))
        assertEquals(null, hlsSuggestedStartUs(playlist(null, ended = true)))
        assertEquals(null, hlsSuggestedStartUs(playlist("PRECISE=YES", ended = true)))
    }

    @Test
    fun theServedPlaylistNamesEachSegmentByItsNumberAndKeepsEveryOtherLine() {
        val playlist = assertNotNull(readSwitchablePlaylist(vod("seg"), base))
        assertEquals(
            listOf(
                "#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:2", "#EXT-X-MEDIA-SEQUENCE:7", "#EXT-X-PLAYLIST-TYPE:VOD",
                "#EXTINF:2.000000,", "https://kite-hls.invalid/segment/7.ts",
                "#EXTINF:2.000000,", "https://kite-hls.invalid/segment/8.ts",
                "#EXTINF:2.000000,", "https://kite-hls.invalid/segment/9.ts",
                "#EXT-X-ENDLIST",
            ),
            playlist.served.trim().lines(),
        )
        assertTrue(playlist.ended)
        assertEquals(listOf(7L, 8L, 9L), playlist.segments.map { it.sequence })
        assertEquals("https://cdn.test/hls/low/seg-1.ts", playlist.at(8)?.address)
        assertEquals(listOf(0L, 2_000_000L, 4_000_000L), playlist.segments.map { it.startMicros })
        assertNull(playlist.at(6))
        assertNull(playlist.at(10))
    }

    @Test
    fun theServedPlaylistFindsAnAdvertisementBesideTheRealOne() {
        val tag = "#EXT-X-DATERANGE:ID=\"ad\",CLASS=\"com.apple.hls.interstitial\",START-DATE=\"2026-10-07T21:34:04.000Z\","
        val text = vod("seg").replace(
            "#EXT-X-PLAYLIST-TYPE:VOD\n",
            "#EXT-X-PLAYLIST-TYPE:VOD\n${tag}X-ASSET-URI=\"ad-0.m3u8\",X-RESUME-OFFSET=0\n" +
                "${tag}X-ASSET-LIST=\"https://ads.test/list.json?a=1\"\n",
        )
        val served = assertNotNull(readSwitchablePlaylist(text, base)).served
        assertTrue("${tag}X-ASSET-URI=\"https://cdn.test/hls/low/ad-0.m3u8\",X-RESUME-OFFSET=0\n" in served, served)
        assertTrue("${tag}X-ASSET-LIST=\"https://ads.test/list.json?a=1\"\n" in served, served)
    }

    /** The three readers of a range gave two answers to the third and the fourth (#1351). */
    @Test
    fun aByteRangeReadsTheSameEverywhere() {
        val cases = mapOf(
            "100" to (100L to null), "100@50" to (100L to 50L), "100@x" to null, "0@50" to (0L to 50L),
            " 100 @ 50 " to (100L to 50L), "-1" to null, "100@-1" to null, "x" to null, "" to null, "100@" to null,
        )
        for ((text, range) in cases) assertEquals(range, parseHlsByteRange(text), "for \"$text\"")
    }

    @Test
    fun byteRangesBecomeWholeAddressesOfTheSwitch() {
        val text = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"all.m4s\",BYTERANGE=\"800@0\"\n" +
            "#EXTINF:2.0,\n#EXT-X-BYTERANGE:1000@800\nall.m4s\n#EXTINF:2.0,\n#EXT-X-BYTERANGE:500\nall.m4s\n#EXT-X-ENDLIST\n"
        val playlist = assertNotNull(readSwitchablePlaylist(text, base))
        assertFalse("BYTERANGE" in playlist.served, playlist.served)
        assertTrue("#EXT-X-MAP:URI=\"https://kite-hls.invalid/init.m4s\"" in playlist.served, playlist.served)
        val init = assertNotNull(playlist.init)
        assertEquals(Triple("https://cdn.test/hls/low/all.m4s", 0L, 800L), Triple(init.address, init.offset, init.length))
        assertEquals(listOf(800L to 1000L, 1800L to 500L), playlist.segments.map { it.offset to it.length })
    }

    @Test
    fun whatTheSwitchDoesNotServeIsNotRead() {
        assertNull(readSwitchablePlaylist("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nlow.m3u8\n", base), "a master playlist")
        assertNull(readSwitchablePlaylist(vod("seg", extra = "#EXT-X-DEFINE:NAME=\"a\",VALUE=\"b\"\n"), base), "variables")
        assertNull(readSwitchablePlaylist(vod("seg-{\$token}"), base), "a variable from the master")
        assertNull(readSwitchablePlaylist(vod("seg", extra = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k\"\n"), base), "sample encryption")
        val mapAfterSegment = "#EXTM3U\n#EXTINF:2,\na.m4s\n#EXT-X-MAP:URI=\"b.mp4\"\n#EXTINF:2,\nb.m4s\n"
        assertNull(readSwitchablePlaylist(mapAfterSegment, base), "a map after a segment that has none")
        assertNull(readSwitchablePlaylist("not a playlist", base))
    }

    /**
     * A playlist with a map for each part, as an inserted advertisement writes it, is read whole
     * (#621). FFmpeg is shown only the first map, because its MP4 reader keeps the first `moov` it reads.
     */
    @Test
    fun aPlaylistWithAMapForEachPartIsReadWholeAndShowsOnlyTheFirst() {
        val text = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MAP:URI=\"main.mp4\"\n#EXTINF:2,\na.m4s\n" +
            "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad.mp4\"\n#EXTINF:2,\nb.m4s\n" +
            "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"main.mp4\"\n#EXTINF:2,\nc.m4s\n#EXT-X-ENDLIST\n"
        val playlist = assertNotNull(readSwitchablePlaylist(text, base))
        assertEquals(3, playlist.segments.size)
        assertEquals(1, playlist.served.lines().count { it.startsWith("#EXT-X-MAP") }, playlist.served)
        assertTrue(playlist.ended)
        assertFalse(playlist.truncated)
    }

    @Test
    fun theDatesOfAPlaylistCarryFromATaggedSegmentToTheNext() {
        val read = assertNotNull(readDatedPlaylist(playlist(10, 4, mapOf(10L to "2026-10-07T21:34:00.000Z")), liveBase))
        assertEquals(listOf(10L, 11L, 12L, 13L), read.segments.map { it.sequence })
        assertEquals(listOf(0L, 2L, 4L, 6L).map { origin + it * 1_000_000 }, read.segments.map { it.dateMicros })
        assertEquals(address(12), read.segments[2].address)
        assertEquals(2_000_000L, read.segments[2].durationMicros)
    }

    @Test
    fun aDiscontinuityWithoutItsOwnDateHasNone() {
        val text = playlist(0, 4, mapOf(0L to "2026-10-07T21:34:00Z", 3L to "2026-10-07T22:00:00Z"), discontinuityAt = 2)
        val dates = assertNotNull(readDatedPlaylist(text, liveBase)).segments.map { it.dateMicros }
        assertEquals(listOf(origin, origin + 2_000_000, null, origin + 26 * 60_000_000L), dates)
    }

    @Test
    fun aMasterPlaylistAndTextThatIsNoPlaylistGiveNoSegments() {
        assertNull(readDatedPlaylist("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nvideo.m3u8\n", liveBase))
        assertNull(readDatedPlaylist("segment-0.ts\n", liveBase))
    }

    /** Every tag with one ID describes one range, and only one of them needs the start (#1201). */
    @Test
    fun theTagsOfOneDateRangeArePutTogether() {
        fun range(vararg tags: String) = assertNotNull(
            readDatedPlaylist("#EXTM3U\n" + tags.joinToString("") { "#EXT-X-DATERANGE:$it\n" } + "#EXTINF:2,\na.ts\n", liveBase),
        ).dateRanges.single()
        val splice = range(
            "ID=\"splice-1\",START-DATE=\"2026-10-07T21:34:01Z\",PLANNED-DURATION=60,SCTE35-OUT=0xFC01",
            "ID=\"splice-1\",DURATION=12.5,SCTE35-IN=0xFC02",
        )
        assertEquals(12_500_000L, splice.duration?.inWholeMicroseconds)
        assertEquals("0xFC01", splice.attributes["SCTE35-OUT"])
        assertEquals("0xFC02", splice.attributes["SCTE35-IN"])
        val advert = range(
            "ID=\"ad\",CLASS=\"com.apple.hls.interstitial\",START-DATE=\"2026-10-07T21:34:01Z\",X-ASSET-URI=\"ad.m3u8\"",
            "ID=\"ad\",START-DATE=\"2026-10-07T21:34:01Z\",DURATION=30",
        )
        assertEquals("com.apple.hls.interstitial", advert.className)
        assertEquals("https://cdn.test/live/ad.m3u8", advert.attributes["X-ASSET-URI"])
        assertEquals(30L, advert.duration?.inWholeSeconds)
    }

    @Test
    fun theDateRangesOfAPlaylistAreReadWithEveryAttribute() {
        val text = playlist(0, 2, mapOf(0L to "2026-10-07T21:34:00Z")).replace(
            "#EXTM3U\n",
            "#EXTM3U\n" +
                "#EXT-X-DATERANGE:ID=\"ad-1\",CLASS=\"com.example.ad\",START-DATE=\"2026-10-07T21:34:01Z\",DURATION=2.5,X-COM-EXAMPLE=\"a, b\"\n" +
                "#EXT-X-DATERANGE:ID=\"next\",START-DATE=\"2026-10-07T21:34:02Z\",END-DATE=\"2026-10-07T21:34:05Z\",END-ON-NEXT=YES\n" +
                "#EXT-X-DATERANGE:ID=\"no start\",DURATION=1\n" +
                "#EXT-X-DATERANGE:START-DATE=\"2026-10-07T21:34:02Z\"\n",
        )
        val ranges = assertNotNull(readDatedPlaylist(text, liveBase)).dateRanges
        assertEquals(listOf("ad-1", "next"), ranges.map { it.id }, "a range needs an ID, and a START-DATE in one of its tags")
        val (ad, next) = ranges
        assertEquals("com.example.ad", ad.className)
        assertEquals((origin + 1_000_000) / 1_000, ad.startDateMillis)
        assertEquals(2_500_000L, ad.duration?.inWholeMicroseconds)
        assertEquals("a, b", ad.attributes["X-COM-EXAMPLE"])
        assertEquals(3_000_000L, next.duration?.inWholeMicroseconds, "the length from END-DATE")
        assertTrue(next.endOnNext)
        assertNull(next.className)
    }

    /** An interstitial's address is relative to the playlist that holds its tag (#1141). */
    @Test
    fun theAssetsOfADateRangeAreFoundBesideTheirPlaylist() {
        val text = playlist(0, 2, mapOf(0L to "2026-10-07T21:34:00Z")).replace(
            "#EXTM3U\n",
            "#EXTM3U\n" +
                "#EXT-X-DATERANGE:ID=\"a\",START-DATE=\"2026-10-07T21:34:01Z\",X-ASSET-LIST=\"ads/break1.json\",X-NOTE=\"ads/note\"\n" +
                "#EXT-X-DATERANGE:ID=\"b\",START-DATE=\"2026-10-07T21:34:02Z\",X-ASSET-URI=\"https://ads.example/b.m3u8\"\n",
        )
        val (a, b) = assertNotNull(readDatedPlaylist(text, "https://cdn.example/show/v5/prog.m3u8")).dateRanges
        assertEquals("https://cdn.example/show/v5/ads/break1.json", a.attributes["X-ASSET-LIST"])
        assertEquals("ads/note", a.attributes["X-NOTE"], "any other attribute is as the tag wrote it")
        assertEquals("https://ads.example/b.m3u8", b.attributes["X-ASSET-URI"])
    }

    @Test
    fun theStandInsEventsComeBackOnTheSegmentTheyPrecede() {
        val event = io.github.yuroyami.kiteplayer.DashEvent(
            kotlin.time.Duration.ZERO, null, "urn:example:\"quoted\",scheme", "v", "7", byteArrayOf(0, 0x7F, -1), false,
        )
        val period = io.github.yuroyami.kiteplayer.PeriodStart(
            kotlin.time.Duration.ZERO, "ad", kotlin.time.Duration.parse("20s"), kotlin.time.Duration.parse("10s"),
        )
        val lines = playlist(0, 3, emptyMap()).lines().toMutableList()
        val second = lines.indexOf("segment-1.ts") - 1
        lines.add(second, assertNotNull(standInEventTag(1_500_000, event)))
        lines.add(second, assertNotNull(standInEventTag(0, period)))
        val segments = assertNotNull(readDatedPlaylist(lines.joinToString("\n"), liveBase)).segments
        assertEquals(listOf(0, 2, 0), segments.map { it.events.size })
        val (start, read) = segments[1].events
        assertEquals(period, start)
        assertEquals(event.copy(position = kotlin.time.Duration.parse("1.5s")), read)
    }

    @Test
    fun theDateFormsPackagersWriteAreRead() {
        assertEquals(origin, parseProgramDateTimeMicros("2026-10-07T21:34:00Z"))
        assertEquals(origin + 123_000, parseProgramDateTimeMicros("2026-10-07T21:34:00.123Z"))
        assertEquals(origin + 123_456, parseProgramDateTimeMicros("2026-10-07T21:34:00.123456789Z"))
        assertEquals(origin, parseProgramDateTimeMicros("2026-10-07T23:34:00+02:00"))
        assertEquals(origin, parseProgramDateTimeMicros("2026-10-07T23:34:00+0200"))
        assertEquals(origin, parseProgramDateTimeMicros("2026-10-07T16:34:00-05:00"))
        assertEquals(origin, parseProgramDateTimeMicros("2026-10-07T21:34:00"))
        assertNull(parseProgramDateTimeMicros("yesterday"))
        assertNull(parseProgramDateTimeMicros("2026-13-07T21:34:00Z"))
    }

    /** A master playlist with five variants, three audio groups and an I-frame playlist. */
    private companion object {
        val MASTER = listOf(
            "#EXTM3U",
            "#EXT-X-VERSION:6",
            "#EXT-X-INDEPENDENT-SEGMENTS",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"stereo\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"audio/en.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"stereo\",NAME=\"Deutsch\",LANGUAGE=\"de\",URI=\"audio/de.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"surround\",NAME=\"English 5.1\",LANGUAGE=\"en\",URI=\"audio/en-51.m3u8\"",
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English\",LANGUAGE=\"en\",URI=\"subs/en.m3u8\"",
            "",
            "#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS=\"avc1.4d401e,mp4a.40.2\",AUDIO=\"stereo\",SUBTITLES=\"subs\"",
            "video/360.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720,CODECS=\"avc1.4d401f,mp4a.40.2\",AUDIO=\"stereo\",SUBTITLES=\"subs\"",
            "video/720.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028,mp4a.40.2\",AUDIO=\"stereo\",SUBTITLES=\"subs\"",
            "video/1080.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080,CODECS=\"hvc1.2.4.L123.B0,ec-3\",VIDEO-RANGE=PQ,AUDIO=\"surround\"",
            "video/1080-hdr.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.5\",AUDIO=\"stereo\"",
            "audio-only.m3u8",
            "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=200000,RESOLUTION=640x360,URI=\"video/360-iframes.m3u8\"",
            "",
        ).joinToString("\n")
    }
}
