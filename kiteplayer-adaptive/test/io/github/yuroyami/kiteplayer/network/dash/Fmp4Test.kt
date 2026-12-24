package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.network.dash.Mp4Bytes.Sample
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The fragments of an MP4 subtitle track, read from bytes written here (#402). */
class Fmp4Test {

    @Test
    fun anInitializationSegmentGivesItsTrack() {
        val track = Fmp4.tracks(Mp4Bytes.init(trackId = 3, timescale = 1000, handler = "subt", sampleEntry = "stpp", defaultDuration = 1500)).single()
        assertEquals(3L, track.id)
        assertEquals(1000L, track.timescale)
        assertEquals("subt", track.handler)
        assertEquals("stpp", track.sampleEntry)
        assertEquals(1500L, track.defaultDuration)
    }

    @Test
    fun aSegmentGivesItsSamplesWithTheirTimes() {
        val track = Fmp4.tracks(Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "text", sampleEntry = "wvtt")).single()
        val segment = Mp4Bytes.segment(1, decodeTime = 90_000, listOf(Sample(2000, byteArrayOf(1, 2, 3)), Sample(3000, byteArrayOf(4, 5))))
        val samples = Fmp4.samples(segment, track)
        assertEquals(listOf(90_000L, 92_000L), samples.map { it.decodeTime })
        assertEquals(listOf(2000L, 3000L), samples.map { it.duration })
        assertContentEquals(byteArrayOf(1, 2, 3), samples[0].data)
        assertContentEquals(byteArrayOf(4, 5), samples[1].data)
    }

    @Test
    fun aSampleWithNoDurationLeansOnTheTrackDefault() {
        val track = Fmp4.tracks(Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "subt", sampleEntry = "stpp", defaultDuration = 1500)).single()
        val samples = Fmp4.samples(Mp4Bytes.segment(1, decodeTime = 0, listOf(Sample(null, byteArrayOf(9)), Sample(null, byteArrayOf(8)))), track)
        assertEquals(listOf(0L, 1500L), samples.map { it.decodeTime })
    }

    /** A subtitle track whose samples last one tick and are [defaultSize] bytes unless a fragment says otherwise. */
    private fun defaultsTrack(defaultSize: Long = 0) =
        Fmp4.tracks(Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "subt", sampleEntry = "stpp", defaultDuration = 1, defaultSize = defaultSize)).single()

    @Test
    fun zeroSizeSamplesPastTheBudgetAreRefusedBeforeAnyIsMade() {
        // A few dozen bytes that ask for four billion samples of no bytes each (#474).
        val segment = Mp4Bytes.defaultRuns(1, listOf(0xFFFF_FFFFL))
        assertTrue(segment.size < 100, "the segment is ${segment.size} bytes")
        assertFailsWith<Fmp4UnsupportedException> { Fmp4.fragments(segment, defaultsTrack()) }
    }

    @Test
    fun theBudgetCountsEveryRunOfTheSegment() {
        val track = defaultsTrack()
        assertEquals(10, Fmp4.samples(Mp4Bytes.defaultRuns(1, listOf(4, 6)), track, maxSamples = 10).size)
        assertFailsWith<Fmp4UnsupportedException> { Fmp4.samples(Mp4Bytes.defaultRuns(1, listOf(5, 6)), track, maxSamples = 10) }
    }

    @Test
    fun zeroSizeSamplesWithinTheBudgetRead() {
        val samples = Fmp4.samples(Mp4Bytes.defaultRuns(1, listOf(3)), defaultsTrack())
        assertEquals(listOf(0L, 1L, 2L), samples.map { it.decodeTime })
        assertTrue(samples.all { it.data.isEmpty() })
    }

    /**
     * A box with no payload at the end of its segment, and a configuration record shorter than its
     * fixed fields, are refused as the reader's own malformed input, which the DASH readers turn
     * into theirs, rather than an index error that escaped them (#754).
     */
    @Test
    fun aTruncatedBoxIsTheReadersOwnRefusal() {
        val emptyTkhd = Mp4Bytes.box("moov", Mp4Bytes.box("trak", Mp4Bytes.box("tkhd", ByteArray(0))))
        assertFailsWith<Fmp4UnsupportedException> { Fmp4.tracks(emptyTkhd) }
        val emptyMvhd = Mp4Bytes.box("moov", Mp4Bytes.box("mvhd", ByteArray(0)))
        assertFailsWith<Fmp4UnsupportedException> { Fmp4.tracks(emptyMvhd) }
        val emptyTfdt = Mp4Bytes.box(
            "moof",
            Mp4Bytes.fullBox("mfhd", 0, 0, Mp4Bytes.u32(1)) +
                Mp4Bytes.box("traf", Mp4Bytes.fullBox("tfhd", 0, 0x020000, Mp4Bytes.u32(1)) + Mp4Bytes.box("tfdt", ByteArray(0))),
        )
        assertFailsWith<Fmp4UnsupportedException> { Fmp4.fragments(emptyTfdt, defaultsTrack()) }
    }

    @Test
    fun aConfigurationRecordShorterThanItsFieldsIsRefused() {
        val full = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1, 1), pps = byteArrayOf(0x68, 1))
        val good = Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "avc1", entry = full)).single()
        // The same entry with an avcC of three bytes: no length size, no counts.
        val cut = Mp4Bytes.box("avc1", ByteArray(78) + Mp4Bytes.box("avcC", byteArrayOf(1, 0x64, 0)))
        val bad = Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "avc1", entry = cut)).single()
        assertFailsWith<Fmp4UnsupportedException> { io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite.inBandParameterSets(bad, good) }
    }

    /**
     * In the older form of a multiplexed segment, with no base flag in either tfhd, the second
     * track fragment's data starts where the first's ends, as ISO/IEC 14496-12, 8.8.7.1 says. The
     * reader used to start it at the moof and so gave the second track the first one's bytes (#753).
     */
    @Test
    fun aSecondTrackFragmentStartsWhereTheFirstOnesDataEnds() {
        fun traf(id: Long, offset: Long?, sizes: List<Long>): ByteArray {
            val runFlags = 0x200 or (if (offset != null) 0x1 else 0)
            val fields = Mp4Bytes.u32(sizes.size.toLong()) + (offset?.let { Mp4Bytes.u32(it) } ?: ByteArray(0)) +
                sizes.fold(ByteArray(0)) { acc, size -> acc + Mp4Bytes.u32(size) }
            return Mp4Bytes.box("traf", Mp4Bytes.fullBox("tfhd", 0, 0, Mp4Bytes.u32(id)) + Mp4Bytes.fullBox("trun", 0, runFlags, fields))
        }
        fun moof(offset: Long) = Mp4Bytes.box("moof", Mp4Bytes.fullBox("mfhd", 0, 0, Mp4Bytes.u32(1)) + traf(1, offset, listOf(3, 2)) + traf(2, null, listOf(4)))
        val payload = byteArrayOf(1, 1, 1, 2, 2, 9, 8, 7, 6)
        val segment = moof(moof(0).size + 8L) + Mp4Bytes.box("mdat", payload)
        val second = Fmp4.samples(segment, defaultsTrack().let { Fmp4.Track(2, it.timescale, it.handler, it.sampleEntry, it.defaultDuration, it.defaultSize, it.defaultFlags, null, 0) })
        assertEquals(1, second.size)
        assertContentEquals(byteArrayOf(9, 8, 7, 6), second.single().data, "the second track's sample")
        val first = Fmp4.samples(segment, defaultsTrack().let { Fmp4.Track(1, it.timescale, it.handler, it.sampleEntry, it.defaultDuration, it.defaultSize, it.defaultFlags, null, 0) })
        assertEquals(listOf(listOf<Byte>(1, 1, 1), listOf<Byte>(2, 2)), first.map { it.data.toList() })
    }

    @Test
    fun aRunWhoseSampleFieldsRunPastItsBoxIsRefused() {
        // A run that says it lists the sizes of 1000 samples and lists two.
        val trun = Mp4Bytes.fullBox("trun", 0, 0x1 or 0x200, Mp4Bytes.u32(1000) + Mp4Bytes.u32(0) + Mp4Bytes.u32(1) + Mp4Bytes.u32(1))
        val tfhd = Mp4Bytes.fullBox("tfhd", 0, 0x020000, Mp4Bytes.u32(1))
        val segment = Mp4Bytes.box("moof", Mp4Bytes.fullBox("mfhd", 0, 0, Mp4Bytes.u32(1)) + Mp4Bytes.box("traf", tfhd + trun)) +
            Mp4Bytes.box("mdat", ByteArray(2))
        val refused = assertFailsWith<IllegalArgumentException> { Fmp4.fragments(segment, defaultsTrack()) }
        assertEquals("a run's sample fields run past its box", refused.message)
    }

    @Test
    fun defaultSizedSamplesThatOverrunTheSegmentAreRefused() {
        val segment = Mp4Bytes.defaultRuns(1, listOf(1000), mdat = ByteArray(10), tfhdSize = 100)
        val refused = assertFailsWith<IllegalArgumentException> { Fmp4.fragments(segment, defaultsTrack()) }
        assertEquals("a sample lies outside its segment", refused.message)
    }

    @Test
    fun theFragmentsDefaultSizeIsReadForEachSample() {
        val segment = Mp4Bytes.defaultRuns(1, listOf(3), mdat = byteArrayOf(1, 2, 3, 4, 5, 6), tfhdSize = 2)
        val samples = Fmp4.samples(segment, defaultsTrack(defaultSize = 9))
        assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(3, 4), listOf<Byte>(5, 6)), samples.map { it.data.toList() })
    }

    @Test
    fun aBaseOffsetPastTheSegmentIsRefusedRatherThanCutToItsLowBits() {
        // The segment's last byte is the one sample's data, and 2^32 above it cut to 32 bits lands on it.
        val last = (Mp4Bytes.defaultRuns(1, listOf(1), mdat = byteArrayOf(7), tfhdSize = 1, baseOffset = 0).size - 1).toLong()
        assertEquals(listOf<Byte>(7), Fmp4.samples(Mp4Bytes.defaultRuns(1, listOf(1), mdat = byteArrayOf(7), tfhdSize = 1, baseOffset = last), defaultsTrack()).single().data.toList())
        val beyond = Mp4Bytes.defaultRuns(1, listOf(1), mdat = byteArrayOf(7), tfhdSize = 1, baseOffset = (1L shl 32) + last)
        assertFailsWith<IllegalArgumentException> { Fmp4.samples(beyond, defaultsTrack()) }
    }

    @Test
    fun anotherTracksFragmentGivesNoSample() {
        val track = Fmp4.tracks(Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "subt", sampleEntry = "stpp")).single()
        assertEquals(emptyList(), Fmp4.samples(Mp4Bytes.segment(2, decodeTime = 0, listOf(Sample(1000, byteArrayOf(1)))), track))
    }

    @Test
    fun anEditListGivesTheTrackItsTimeOffsetAsFFmpegWorksItOut() {
        fun offset(vararg edits: Pair<Long, Long>, movieTimescale: Long = 1000) =
            Fmp4.tracks(Mp4Bytes.init(1, 15_360, "vide", "avc1", edits = edits.toList(), movieTimescale = movieTimescale)).single().timeOffset
        assertEquals(0L, offset(), "no edit list")
        assertEquals(1024L, offset(0L to 1024L), "one edit that starts two frames into the media")
        // An empty edit of 66 ms of the movie is 1013.76 ticks of the media, which FFmpeg's
        // av_rescale rounds to 1014, and which count the other way (#755).
        assertEquals(10L, offset(66L to -1L, 0L to 1024L))
        assertEquals(-1014L, offset(66L to -1L, 0L to 0L))
        // FFmpeg's mov_build_index takes the start of the first edit in the media whatever follows
        // it, and only warns of the rest (#755).
        assertEquals(1024L, offset(0L to 1024L, 0L to 4096L), "a list of more edits still starts where its first does")
        assertEquals(10L, offset(66L to -1L, 0L to 1024L, 100L to 9_000L), "a third edit changes nothing")
        assertEquals(0L, offset(66L to -1L, 0L to 1024L, movieTimescale = 0), "nor without a movie timescale")
    }

    private val keyId = ByteArray(16) { (0xA0 + it).toByte() }
    private val iv = ByteArray(16) { (it + 1).toByte() }
    private val avc = Mp4Bytes.avc1(sps = byteArrayOf(0x67, 1, 1), pps = byteArrayOf(0x68, 1))

    @Test
    fun aProtectedTrackSaysHowItIsProtected() {
        val entry = Mp4Bytes.protectedEntry(avc, "cbcs", keyId, constantIv = iv, crypt = 1, skip = 9)
        val track = Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "encv", entry = entry)).single()
        assertEquals("encv", track.sampleEntry)
        val protection = assertNotNull(track.protection)
        assertEquals("avc1", protection.format)
        assertEquals("cbcs", protection.scheme)
        assertTrue(protection.isProtected)
        assertEquals("a0a1a2a3a4a5a6a7a8a9aaabacadaeaf", protection.keyId)
        assertEquals(0, protection.ivSize)
        assertContentEquals(iv, protection.constantIv)
        assertEquals(1 to 9, protection.cryptBlocks to protection.skipBlocks)
    }

    @Test
    fun aTrackWhoseSamplesCarryTheirIvHasNoConstantOne() {
        val entry = Mp4Bytes.protectedEntry(Mp4Bytes.mp4a(), "cenc", keyId, ivSize = 8, picture = false)
        val protection = assertNotNull(Fmp4.tracks(Mp4Bytes.init(1, 48_000, "soun", "enca", entry = entry)).single().protection)
        assertEquals("mp4a", protection.format)
        assertEquals(8, protection.ivSize)
        assertEquals(null, protection.constantIv)
    }

    @Test
    fun aProtectedTrackWithoutItsProtectionIsTheClearTrack() {
        val clears = listOf(
            Triple("vide", avc, true), Triple("soun", Mp4Bytes.mp4a(), false),
            Triple("vide", Mp4Bytes.hevcEntry("hvc1", byteArrayOf(0x40, 1), byteArrayOf(0x42, 1), byteArrayOf(0x44, 1)), true),
        )
        for ((handler, clear, picture) in clears) {
            val clearTrack = Fmp4.tracks(Mp4Bytes.init(1, 1000, handler, "", entry = clear)).single()
            val entry = Mp4Bytes.protectedEntry(clear, "cenc", keyId, ivSize = 8, picture = picture)
            val track = Fmp4.tracks(Mp4Bytes.init(1, 1000, handler, "", entry = entry)).single()
            assertTrue(!Fmp4Rewrite.sameCodec(track, clearTrack), "the protected entry is another one")
            val plain = track.unprotected()
            assertEquals(null, plain.protection)
            assertEquals(clearTrack.sampleEntry, plain.sampleEntry)
            assertContentEquals(clear, plain.sampleEntryBytes)
            assertTrue(Fmp4Rewrite.sameLayout(plain, clearTrack) && Fmp4Rewrite.joins(plain, clearTrack))
            assertContentEquals(Fmp4Rewrite.inBandParameterSets(clearTrack, clearTrack), Fmp4Rewrite.inBandParameterSets(plain, clearTrack))
        }
    }

    @Test
    fun aClearTrackHasNoProtectionToTakeOff() {
        val track = Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "avc1", entry = avc)).single()
        assertEquals(null, track.protection)
        assertSame(track, track.unprotected())
    }

    @Test
    fun everySampleDescriptionSaysWhetherItIsProtected() {
        // A stream with clear segments at its start lists the protected description, then the clear one (#1522).
        val entry = Mp4Bytes.protectedEntry(avc, "cenc", keyId, ivSize = 8)
        val track = Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "encv", entry = entry, more = listOf(avc), defaultDescription = 2)).single()
        assertEquals(listOf("avc1", null), track.protections.map { it?.format })
        assertEquals(2L, track.defaultDescription)
    }

    @Test
    fun aProtectionThatNamesNoKeyStillReadsAsProtected() {
        val sinf = Mp4Bytes.box("sinf", Mp4Bytes.box("frma", "avc1".encodeToByteArray()))
        val entry = Mp4Bytes.box("encv", avc.copyOfRange(8, avc.size) + sinf)
        val protection = assertNotNull(Fmp4.tracks(Mp4Bytes.init(1, 1000, "vide", "encv", entry = entry)).single().protection)
        assertTrue(protection.isProtected)
        assertEquals(null, protection.keyId)
    }
}
