package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.network.Aes128Cbc
import io.github.yuroyami.kiteplayer.network.HlsVariant
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The variant switch of an HLS stream (#464), with no FFmpeg: the playlist it serves in place of a
 * variant's, which bytes each of its addresses gives, and when it refuses a change.
 */
class HlsSwitchingTest {

    private val base = "https://cdn.test/hls/low/index.m3u8"

    /** [text] read as the switch reads it, with the switch's own addresses. */
    private fun readSwitchablePlaylist(text: String, base: String) =
        io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist(text, base, HlsVariantSwitch.INIT, HlsVariantSwitch.SEGMENT)

    private fun vod(name: String, count: Int = 3, seconds: String = "2.000000", extra: String = "") = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        append(extra)
        for (n in 0 until count) append("#EXTINF:$seconds,\n$name-$n.ts\n")
        append("#EXT-X-ENDLIST\n")
    }

    @Test
    fun aKeyKeepsItsLineWithItsAddressResolved() {
        val text = vod("seg", extra = "#EXT-X-KEY:METHOD=AES-128,URI=\"../key.bin\",IV=0x01\n")
        val playlist = assertNotNull(readSwitchablePlaylist(text, base))
        assertTrue("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.test/hls/key.bin\",IV=0x01" in playlist.served, playlist.served)
        assertTrue(playlist.segments.all { it.keyAddress == "https://cdn.test/hls/key.bin" && it.keyIv?.last() == 1.toByte() })
        val other = assertNotNull(readSwitchablePlaylist(vod("seg", extra = "#EXT-X-KEY:METHOD=AES-128,URI=\"other.bin\",IV=0x01\n"), base))
        assertFalse(sameSegments(playlist, other), "another key cannot decrypt the same address of the switch")
        assertTrue(sameSegments(playlist, assertNotNull(readSwitchablePlaylist(text, "https://cdn.test/hls/high/index.m3u8"))))
    }

    @Test
    fun aPlaylistWithAnInitializationKeepsItsKeyLines() {
        // FFmpeg decrypts every segment itself, with the key the served playlist names (#866).
        val before = assertNotNull(readSwitchablePlaylist(mp4Vod("low", "#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0x0A0b\n"), base))
        assertTrue("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.test/hls/low/k\",IV=0x0A0b\n#EXT-X-MAP" in before.served, before.served)
        assertTrue(before.served.endsWith("#EXT-X-ENDLIST\n"), before.served)
        val init = assertNotNull(before.init)
        assertEquals("https://cdn.test/hls/low/k", init.keyAddress)
        assertEquals(ByteArray(14).toList() + listOf<Byte>(0x0A, 0x0B), init.keyIv?.toList())
        assertEquals(7, init.sequence, "the number of the segment after it, for a key with no IV")
        assertTrue(before.segments.all { it.keyAddress == init.keyAddress })

        val after = "#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n#EXTINF:2,\na.m4s\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:2,\nb.m4s\n"
        val late = assertNotNull(readSwitchablePlaylist(after, base))
        assertEquals("", assertNotNull(late.init).key, "a key after the tag leaves the initialization plain")
        assertEquals(listOf("https://cdn.test/hls/low/k", null), late.segments.map { it.keyAddress })
        assertEquals(null, late.segments[0].keyIv)
        assertEquals(2, late.served.lines().count { it.startsWith("#EXT-X-KEY") }, late.served)

        // Variants of an MP4 stream may each have a key of their own.
        val other = assertNotNull(readSwitchablePlaylist(mp4Vod("low", "#EXT-X-KEY:METHOD=AES-128,URI=\"other\"\n"), base))
        assertTrue(sameSegments(before, other))
        assertNull(readSwitchablePlaylist(mp4Vod("low", "#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0xNO\n"), base), "an IV that is no number")
    }

    @Test
    fun endedPlaylistsMatchOnlyWhenEverySegmentStartsAtTheSameTime() {
        val low = assertNotNull(readSwitchablePlaylist(vod("low"), base))
        assertTrue(sameSegments(low, assertNotNull(readSwitchablePlaylist(vod("high"), base))))
        val lastLonger = vod("high").replace("#EXTINF:2.000000,\nhigh-2.ts", "#EXTINF:2.033333,\nhigh-2.ts")
        assertTrue(sameSegments(low, assertNotNull(readSwitchablePlaylist(lastLonger, base))), "one frame apart")
        assertFalse(sameSegments(low, assertNotNull(readSwitchablePlaylist(vod("high", seconds = "2.033333"), base))), "drifting apart")
        assertFalse(sameSegments(low, assertNotNull(readSwitchablePlaylist(vod("high", count = 2, seconds = "3.000000"), base))))
        assertFalse(sameSegments(low, assertNotNull(readSwitchablePlaylist(vod("high", count = 4), base))))
        val live = vod("high").replace("#EXT-X-ENDLIST\n", "").replace("#EXT-X-PLAYLIST-TYPE:VOD\n", "")
        assertFalse(sameSegments(low, assertNotNull(readSwitchablePlaylist(live, base))), "a live playlist and an ended one")
    }

    private fun live(name: String, first: Int, count: Int, dateOfFirst: String? = null) = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        if (dateOfFirst != null) append("#EXT-X-PROGRAM-DATE-TIME:$dateOfFirst\n")
        for (n in first until first + count) append("#EXTINF:2.000000,\n$name-$n.ts\n")
    }

    @Test
    fun livePlaylistsMatchWhereTheyOverlapAndByDateWhenBothStateOne() {
        fun read(text: String) = assertNotNull(readSwitchablePlaylist(text, base))
        assertTrue(sameSegments(read(live("low", 10, 5)), read(live("high", 12, 5))), "three segments in both")
        assertFalse(sameSegments(read(live("low", 10, 5)), read(live("high", 20, 5))), "no segment in both")
        val dated = read(live("low", 10, 5, "2026-10-08T10:00:20.000Z"))
        assertTrue(sameSegments(dated, read(live("high", 11, 5, "2026-10-08T10:00:22.000Z"))), "segment 11 is at the same date in both")
        assertFalse(sameSegments(dated, read(live("high", 11, 5, "2026-10-08T10:00:30.000Z"))), "the same number, another moment")
    }

    private fun variant(line: String) = HlsVariant(0, 1, parseHlsAttributes(line))

    @Test
    fun aDecoderFollowsOnlyAVariantOfTheSameKind() {
        val low = variant("BANDWIDTH=1,RESOLUTION=320x180,CODECS=\"avc1.42c00d,mp4a.40.2\"")
        assertTrue(HlsVariantSwitch.sameKind(low, variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"avc3.42c01e,mp4a.40.2\"")))
        assertFalse(HlsVariantSwitch.sameKind(low, variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"hvc1.1.6.L93.90,mp4a.40.2\"")), "another codec")
        assertFalse(HlsVariantSwitch.sameKind(low, variant("BANDWIDTH=2,CODECS=\"mp4a.40.2\"")), "sound only")
        assertFalse(
            HlsVariantSwitch.sameKind(low, variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"avc1.42c01e\",AUDIO=\"aac\"")),
            "its sound is a rendition, and the other's is in the segments",
        )
        val hdr = variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"hvc1.2.4.L93.90\",VIDEO-RANGE=PQ")
        assertFalse(HlsVariantSwitch.sameKind(variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"hvc1.2.4.L93.90\""), hdr), "another range")
    }

    /** A reader of [text] at [location] that counts as closed once [close] ran. */
    private class Text(text: String, override val location: String, private val closed: MutableList<String>) : MediaIo {
        private val bytes = text.encodeToByteArray()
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

        override fun close() {
            closed += location
        }
    }

    private suspend fun MediaIo.text(): String = readPlaylist(this, "test").decodeToString().also { close() }

    private val traits = listOf(
        variant("BANDWIDTH=1,RESOLUTION=320x180,CODECS=\"avc1.42c00d,mp4a.40.2\""),
        variant("BANDWIDTH=2,RESOLUTION=640x360,CODECS=\"avc1.42c01e,mp4a.40.2\""),
        variant("BANDWIDTH=3,RESOLUTION=1280x720,CODECS=\"hvc1.1.6.L93.90,mp4a.40.2\""),
    )

    private class Stream(val files: MutableMap<String, String>) {
        /** Files that are no text. */
        val bytes = mutableMapOf<String, ByteArray>()
        val asked = mutableListOf<String>()
        val closed = mutableListOf<String>()
    }

    private fun switchOver(
        stream: Stream,
        initial: Int = 0,
        choose: Int = 1,
        leftOut: (address: String, detail: String) -> Unit = { _, _ -> },
        mayStepDown: Boolean = false,
    ) = HlsVariantSwitch(
        addresses = listOf("https://cdn.test/low.m3u8", "https://cdn.test/high.m3u8", "https://cdn.test/hevc.m3u8"),
        traits = traits,
        initial = initial,
        choose = { choose },
        openAddress = { address ->
            stream.asked += address
            stream.files[address]?.let { Text(it, address, stream.closed) } ?: stream.bytes[address]?.let { BytesMediaIo(it, address) }
        },
        leftOut = leftOut,
        mayStepDownAtOpen = mayStepDown,
    )

    /** The chosen variant is refused at the open, so the next lower one plays (#1459). */
    @Test
    fun anOpenTakesTheNextLowerVariantWhenTheChosenOneCannotBeRead() = runTest {
        val stream = Stream(files().also { it.remove("https://cdn.test/high.m3u8") })
        val skipped = mutableListOf<String>()
        val switch = switchOver(stream, initial = 1, leftOut = { address, _ -> skipped += address }, mayStepDown = true)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals(0, switch.selected)
        assertEquals(listOf("https://cdn.test/high.m3u8"), skipped)
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
    }

    /** A segment that the playing variant marks as missing comes from the nearest one that has it (#1708). */
    @Test
    fun aMissingSegmentComesFromAnotherVariant() = runTest {
        fun gapAt(name: String, n: Int) = vod(name).replace("$name-$n.ts", "#EXT-X-GAP\n$name-$n.ts")
        val files = files()
        files["https://cdn.test/high.m3u8"] = gapAt("high", 1)
        val stream = Stream(files)
        val switch = switchOver(stream, initial = 1)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals(listOf("high 0", "low 1", "high 2"), (7..9).map { assertNotNull(switch.open("https://kite-hls.invalid/segment/$it.ts")).text() })
        assertTrue(stream.asked.none { it.endsWith("high-1.ts") }, "${stream.asked}")
        assertEquals(1, switch.selected)

        files["https://cdn.test/low.m3u8"] = gapAt("low", 1)
        val both = Stream(files)
        val empty = switchOver(both, initial = 1)
        assertNotNull(empty.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals("", assertNotNull(empty.open("https://kite-hls.invalid/segment/8.ts")).text())
        assertTrue(both.asked.none { it.endsWith("-1.ts") }, "${both.asked}")
    }

    /** A move to a variant that cannot be read throws, and the stream goes on as it was (#1459). */
    @Test
    fun aMoveToAVariantThatCannotBeReadThrowsAndChangesNothing() = runTest {
        val files = files()
        val stream = Stream(files)
        val switch = HlsVariantSwitch(
            addresses = listOf("https://cdn.test/low.m3u8", "https://cdn.test/high.m3u8", "https://cdn.test/hevc.m3u8"),
            traits = traits,
            initial = 0,
            choose = { 1 },
            openAddress = { address ->
                if (address.endsWith("high.m3u8")) throw IllegalStateException("403 Forbidden")
                files[address]?.let { Text(it, address, stream.closed) }
            },
        )
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertFailsWith<IllegalStateException> { switch.request(1) }
        assertEquals(0, switch.selected)
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
    }

    private fun files() = mutableMapOf(
        "https://cdn.test/low.m3u8" to vod("low"),
        "https://cdn.test/high.m3u8" to vod("high"),
        "https://cdn.test/hevc.m3u8" to vod("hevc"),
    ).also { files ->
        for (name in listOf("low", "high", "hevc")) for (n in 0..2) files["https://cdn.test/$name-$n.ts"] = "$name $n"
    }

    /**
     * A byte range segment is opened at its range, so a reader that can send the range with its
     * first request costs one request for it rather than a probe and a second request (#619).
     */
    @Test
    fun aByteRangeSegmentIsOpenedAtItsRange() = runTest {
        fun ranged(name: String) = "#EXTM3U\n#EXT-X-VERSION:4\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n" +
            "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:2.0,\n#EXT-X-BYTERANGE:5@10\n$name.ts\n#EXTINF:2.0,\n#EXT-X-BYTERANGE:5\n$name.ts\n#EXT-X-ENDLIST\n"
        val files = mutableMapOf(
            "https://cdn.test/low.m3u8" to ranged("low"),
            "https://cdn.test/high.m3u8" to ranged("high"),
            "https://cdn.test/hevc.m3u8" to ranged("hevc"),
        )
        val whole = "0123456789abcdefghijklmnop".encodeToByteArray()
        val plain = mutableListOf<String>()
        val atRange = mutableListOf<Triple<String, Long, Long?>>()
        val switch = HlsVariantSwitch(
            addresses = listOf("https://cdn.test/low.m3u8", "https://cdn.test/high.m3u8", "https://cdn.test/hevc.m3u8"),
            traits = traits,
            initial = 0,
            choose = { 0 },
            openAddress = { address ->
                plain += address
                files[address]?.let { Text(it, address, mutableListOf()) } ?: BytesMediaIo(whole, address)
            },
            openAddressAt = { address, offset, length ->
                atRange += Triple(address, offset, length)
                BytesMediaIo(whole, address).also { it.seek(offset) }
            },
        )
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals("abcde", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
        assertEquals("fghij", assertNotNull(switch.open("https://kite-hls.invalid/segment/8.ts")).text())
        assertEquals(
            listOf(Triple("https://cdn.test/low.ts", 10L, 5L as Long?), Triple("https://cdn.test/low.ts", 15L, 5L as Long?)),
            atRange.toList(),
        )
        assertTrue(plain.none { it.endsWith(".ts") }, "a ranged segment must not open whole: $plain")
    }

    /**
     * A move reads the other variant's playlist with the switch's lock released, so the segment
     * FFmpeg asks for meanwhile is served rather than held behind a slow origin (#860).
     */
    @Test
    fun aSegmentIsServedWhileAMoveWaitsForTheOtherPlaylist() = runTest {
        val stream = Stream(files())
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        val switch = HlsVariantSwitch(
            addresses = listOf("https://cdn.test/low.m3u8", "https://cdn.test/high.m3u8", "https://cdn.test/hevc.m3u8"),
            traits = traits,
            initial = 0,
            choose = { 1 },
            openAddress = { address ->
                if (address == "https://cdn.test/high.m3u8") slow.await()
                stream.files[address]?.let { Text(it, address, stream.closed) }
            },
        )
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        val move = async { switch.request(1) }
        testScheduler.runCurrent()
        assertFalse(move.isCompleted, "the move must still be waiting for the high playlist")
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
        slow.complete(Unit)
        assertTrue(move.await())
        assertEquals("high 1", assertNotNull(switch.open("https://kite-hls.invalid/segment/8.ts")).text())
    }

    @Test
    fun aSegmentAddressGivesTheBytesOfTheVariantThatPlaysWhenItIsAsked() = runTest {
        val stream = Stream(files())
        val switch = switchOver(stream)
        assertFalse(switch.request(1), "nothing was read yet, so nothing is known to match")
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("https://kite-hls.invalid/segment/8.ts" in served, served)
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
        assertEquals("https://cdn.test/low-1.ts", switch.nameOf("https://kite-hls.invalid/segment/8.ts"))

        assertTrue(switch.request(1))
        assertEquals(1, switch.selected)
        assertEquals("high 1", assertNotNull(switch.open("https://kite-hls.invalid/segment/8.ts")).text())
        assertEquals("https://cdn.test/high-2.ts", switch.nameOf("https://kite-hls.invalid/segment/9.ts"))
        assertEquals("https://cdn.test/high.m3u8", switch.nameOf(HlsVariantSwitch.PLAYLIST))

        // The player's own choice is the variant its chooser names.
        assertTrue(switch.request(null))
        assertEquals(1, switch.selected)
        assertTrue(switch.request(0))
        assertEquals("low 2", assertNotNull(switch.open("https://kite-hls.invalid/segment/9.ts")).text())
        assertNull(switch.open("https://kite-hls.invalid/segment/10.ts"), "no variant has that segment")
        assertNull(switch.open("https://kite-hls.invalid/other"))
        assertEquals(stream.asked.filter { it.endsWith(".m3u8") }.sorted(), stream.closed.filter { it.endsWith(".m3u8") }.sorted(), "every playlist reader was closed")
    }

    @Test
    fun aChangeIsRefusedForAnotherCodecAnotherCutAndAVariantThatCannotBeRead() = runTest {
        val stream = Stream(files())
        stream.files["https://cdn.test/high.m3u8"] = vod("high", count = 2, seconds = "3.000000")
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertFalse(switch.request(1), "its segments are cut elsewhere")
        assertFalse(switch.request(2), "its codec is another")
        assertFalse("https://cdn.test/hevc.m3u8" in stream.asked, "a variant of another codec is not even read")
        stream.files.remove("https://cdn.test/high.m3u8")
        assertFalse(switch.request(1), "its playlist cannot be read")
        assertFalse(switch.request(7), "there is no such variant")
        assertEquals(0, switch.selected)
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.ts")).text())
    }

    @Test
    fun aPlaylistTheSwitchDoesNotServeReachesFFmpegAsItIsAndNeverChanges() = runTest {
        val stream = Stream(files())
        val text = vod("low-{\$token}")
        stream.files["https://cdn.test/low.m3u8"] = text
        val switch = switchOver(stream)
        val reader = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST))
        assertEquals("https://cdn.test/low.m3u8", reader.location, "FFmpeg resolves its addresses against where it came from")
        assertEquals(text, reader.text())
        assertFalse(switch.request(1))
        assertEquals(0, switch.selected)
    }

    @Test
    fun aLiveSegmentTheNewVariantHasNotListedYetIsLookedForOnceMore() = runTest {
        val stream = Stream(mutableMapOf())
        stream.files["https://cdn.test/low.m3u8"] = live("low", 10, 5)
        stream.files["https://cdn.test/high.m3u8"] = live("high", 9, 5)
        for (n in 9..16) {
            stream.files["https://cdn.test/low-$n.ts"] = "low $n"
            stream.files["https://cdn.test/high-$n.ts"] = "high $n"
        }
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertTrue(switch.request(1))
        // FFmpeg still holds the first variant's list, which ends one segment later than the new one's.
        stream.files["https://cdn.test/high.m3u8"] = live("high", 11, 5)
        assertEquals("high 14", assertNotNull(switch.open("https://kite-hls.invalid/segment/14.ts")).text())
        // The next reload is the new variant's.
        val reloaded = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("#EXT-X-MEDIA-SEQUENCE:11" in reloaded, reloaded)
        assertEquals("high 15", assertNotNull(switch.open("https://kite-hls.invalid/segment/15.ts")).text())
    }

    private fun liveMp4(name: String, first: Int, count: Int, tail: String = "") = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
        append("#EXT-X-MAP:URI=\"$name-init.mp4\"\n")
        for (n in first until first + count) append("#EXTINF:2.000000,\n$name-$n.m4s\n")
        append(tail)
    }

    /**
     * A live fMP4 reload that gains a second `EXT-X-MAP`, as an inserted advertisement brings, is
     * served up to it, and the stream holds its variant until the map leaves the window (#621). The
     * reload threw, FFmpeg dropped the playlist, and the stream ended at its first advertisement.
     */
    @Test
    fun aLiveReloadWithASecondMapIsServedUpToItAndHoldsItsVariant() = runTest {
        val stream = Stream(mutableMapOf())
        stream.files["https://cdn.test/low.m3u8"] = liveMp4("low", 10, 5)
        stream.files["https://cdn.test/high.m3u8"] = liveMp4("high", 10, 5)
        for (n in 10..20) {
            stream.files["https://cdn.test/low-$n.m4s"] = "low $n"
            stream.files["https://cdn.test/high-$n.m4s"] = "high $n"
        }
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()

        val ad = "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXTINF:2.000000,\nad-1.m4s\n"
        stream.files["https://cdn.test/low.m3u8"] = liveMp4("low", 11, 5, ad)
        val reloaded = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("#EXT-X-MEDIA-SEQUENCE:11" in reloaded, reloaded)
        assertTrue("segment/15.m4s" in reloaded, "the segments before the map were not served: $reloaded")
        assertFalse("ad" in reloaded, "what follows the second map reached FFmpeg: $reloaded")
        assertFalse("#EXT-X-ENDLIST" in reloaded, "a live playlist was ended")
        assertEquals("low 15", assertNotNull(switch.open("https://kite-hls.invalid/segment/15.m4s")).text())
        assertFalse(switch.request(1), "the stream moved while its playlist went past a map")

        // The advertisement leaves the window, and the playlist reads whole again.
        stream.files["https://cdn.test/low.m3u8"] = liveMp4("low", 16, 5)
        val whole = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("segment/20.m4s" in whole, "the reload after the advertisement was not served whole: $whole")
        assertEquals("low 20", assertNotNull(switch.open("https://kite-hls.invalid/segment/20.m4s")).text())
    }

    /** An H.264 initialization of one picture track, told apart from others by its parameter set [sps]. */
    private fun avcInit(id: Long, timescale: Long, sps: Int): ByteArray =
        Mp4Bytes.init(id, timescale, "vide", Mp4Bytes.avc1(byteArrayOf(0x67, 0x64, 0, sps.toByte()), byteArrayOf(0x68, 1)))

    /** Two live fMP4 variants at 90 kHz whose segment n starts at 2n seconds, and an advertisement's map. */
    private fun liveWithAdvertisement(adInit: ByteArray): Stream {
        val stream = Stream(mutableMapOf())
        stream.files["https://cdn.test/low.m3u8"] = liveMp4("low", 10, 5)
        stream.files["https://cdn.test/high.m3u8"] = liveMp4("high", 10, 5)
        stream.bytes["https://cdn.test/low-init.mp4"] = avcInit(1, 90_000, sps = 1)
        stream.bytes["https://cdn.test/high-init.mp4"] = avcInit(1, 90_000, sps = 2)
        stream.bytes["https://cdn.test/ad-init.mp4"] = adInit
        for (n in 10..20) {
            stream.bytes["https://cdn.test/low-$n.m4s"] = Mp4Bytes.segment(1, n * 180_000L, count = 60, duration = 3_000)
            stream.bytes["https://cdn.test/high-$n.m4s"] = Mp4Bytes.segment(1, n * 180_000L, count = 60, duration = 3_000)
        }
        // The advertisement counts its own time from zero, at 30 kHz, in a track of another number.
        stream.bytes["https://cdn.test/ad-1.m4s"] = Mp4Bytes.segment(2, 0, count = 60, duration = 1_000)
        return stream
    }

    /** An advertisement after segment 15, then the stream again from where it stopped, segment 16 of the files. */
    private fun withAdvertisement(name: String) = liveMp4(
        name, 11, 5,
        "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"ad-init.mp4\"\n#EXTINF:2.000000,\nad-1.m4s\n" +
            "#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"$name-init.mp4\"\n#EXTINF:2.000000,\n$name-16.m4s\n",
    )

    /** The decode time of the first sample of [segment], read against the first initialization [init]. */
    private fun firstDecode(segment: ByteArray, init: ByteArray): Long =
        Fmp4.fragments(segment, Fmp4.tracks(init).single()).first().samples.first().decodeTime

    /**
     * A live reload that gains an advertisement with a map of its own is served whole (#621). Each
     * segment after the map is written for the first map, with its times moved onto the playlist's
     * timeline, and the stream still moves to another variant after the advertisement.
     */
    @Test
    fun aLiveReloadWithAnAdvertisementOfItsOwnMapIsServedWrittenForTheFirstMap() = runTest {
        val stream = liveWithAdvertisement(avcInit(2, 30_000, sps = 3))
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()

        stream.files["https://cdn.test/low.m3u8"] = withAdvertisement("low")
        stream.files["https://cdn.test/high.m3u8"] = withAdvertisement("high")
        val reloaded = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("segment/16.m4s" in reloaded && "segment/17.m4s" in reloaded, "the advertisement was not served: $reloaded")
        assertEquals(1, reloaded.lines().count { it.startsWith("#EXT-X-MAP") }, reloaded)
        assertFalse("#EXT-X-ENDLIST" in reloaded, "a live playlist was ended")

        val first = stream.bytes.getValue("https://cdn.test/low-init.mp4")
        val before = assertNotNull(switch.open("https://kite-hls.invalid/segment/15.m4s")).bytes()
        assertTrue(before.contentEquals(stream.bytes.getValue("https://cdn.test/low-15.m4s")), "the segment before the advertisement changed")
        // Segment 15 ends at 32 s, so the advertisement starts there, at 90 kHz in track 1.
        val ad = assertNotNull(switch.open("https://kite-hls.invalid/segment/16.m4s")).bytes()
        assertEquals(32 * 90_000L, firstDecode(ad, first), "the advertisement was not moved onto the playlist's timeline")
        assertEquals(60, Fmp4.fragments(ad, Fmp4.tracks(first).single()).single().samples.size)

        // The stream resumes at its own 32 s after two seconds of advertisement, so it moves by two seconds.
        assertTrue(switch.request(1), "the stream could not move after the advertisement")
        val after = assertNotNull(switch.open("https://kite-hls.invalid/segment/17.m4s")).bytes()
        assertEquals(34 * 90_000L, firstDecode(after, first), "the segment after the advertisement was not moved")
    }

    /**
     * The switch reads an initialization to learn its tracks, FFmpeg reads it, and the stream comes back
     * to it after an advertisement and on a quality change. The server is asked for it once (#1858).
     */
    @Test
    fun eachInitializationIsAskedForOnce() = runTest {
        val stream = liveWithAdvertisement(avcInit(2, 30_000, sps = 3))
        stream.files["https://cdn.test/low.m3u8"] = withAdvertisement("low")
        stream.files["https://cdn.test/high.m3u8"] = withAdvertisement("high")
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        repeat(2) {
            val init = assertNotNull(switch.open("https://kite-hls.invalid/init.mp4")).bytes()
            assertContentEquals(stream.bytes.getValue("https://cdn.test/low-init.mp4"), init)
        }
        for (n in 11..16) assertNotNull(switch.open("https://kite-hls.invalid/segment/$n.m4s")).bytes()
        assertTrue(switch.request(1), "the stream did not move")
        assertNotNull(switch.open("https://kite-hls.invalid/segment/17.m4s")).bytes()
        assertEquals(
            mapOf("low-init.mp4" to 1, "ad-init.mp4" to 1, "high-init.mp4" to 1),
            stream.asked.map { it.substringAfterLast('/') }.filter { it.endsWith("-init.mp4") }.groupingBy { it }.eachCount(),
        )
    }

    /**
     * A live reload that gains an advertisement whose map cannot be written for the first one, here
     * in another codec, cuts the stream into runs (#621). The run that plays is served up to that
     * map with its end, so its open ends there, and it ends 4 seconds after the first segment read.
     * The playlist was served up to the map with no end, and the stream never went on.
     */
    @Test
    fun aLiveAdvertisementInAnotherCodecEndsTheRunThatPlays() = runTest {
        val hevc = Mp4Bytes.init(2, 30_000, "vide", Mp4Bytes.hvc1(byteArrayOf(0x40, 1), byteArrayOf(0x42, 1), byteArrayOf(0x44, 1)))
        val stream = liveWithAdvertisement(hevc)
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertNotNull(switch.open("https://kite-hls.invalid/segment/14.m4s")).close()
        assertNull(switch.runs(), "a stream of one run listed runs")
        stream.files["https://cdn.test/low.m3u8"] = withAdvertisement("low")
        val reloaded = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("segment/15.m4s" in reloaded, reloaded)
        assertFalse("segment/16.m4s" in reloaded, "an advertisement in another codec reached FFmpeg: $reloaded")
        assertTrue(reloaded.trimEnd().endsWith("#EXT-X-ENDLIST"), "the run that plays did not end: $reloaded")
        val runs = assertNotNull(switch.runs(), "the live stream was not cut into runs")
        assertTrue(runs.live)
        assertEquals(listOf("d0", "d1", "d2"), runs.runs.map { it.key })
        assertEquals(0, runs.playing)
        assertEquals(4_000_000L, runs.endsAt?.micros)
        assertNull(runs.runs.last().duration, "the run at the live edge has a length")
    }

    /**
     * A finished stream whose advertisement is in another codec is served up to that map with its
     * end (#1016), and the rest of the stream is in later stream runs, so nothing is left out (#621).
     * The cut was served as a live playlist with no end, so FFmpeg could not seek and reloaded it up
     * to 100 times.
     */
    @Test
    fun aFinishedStreamCutAtAMapInAnotherCodecEndsThere() = runTest {
        val hevc = Mp4Bytes.init(2, 30_000, "vide", Mp4Bytes.hvc1(byteArrayOf(0x40, 1), byteArrayOf(0x42, 1), byteArrayOf(0x44, 1)))
        val stream = liveWithAdvertisement(hevc)
        stream.files["https://cdn.test/low.m3u8"] = withAdvertisement("low") + "#EXT-X-ENDLIST\n"
        stream.files["https://cdn.test/high.m3u8"] = withAdvertisement("high") + "#EXT-X-ENDLIST\n"
        val told = mutableListOf<String>()
        val switch = switchOver(stream, leftOut = { address, _ -> told += address })
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("segment/15.m4s" in served, served)
        assertFalse("segment/16.m4s" in served, "an advertisement in another codec reached FFmpeg: $served")
        assertTrue(served.trimEnd().endsWith("#EXT-X-ENDLIST"), "the cut of a finished playlist lost its end: $served")
        assertEquals(emptyList(), told, "a run boundary left something out")
        assertEquals(listOf("d0", "d1", "d2"), assertNotNull(switch.runs()).runs.map { it.key })
        // A live open serves the run at the live edge, which goes on, and tells nothing.
        val live = liveWithAdvertisement(hevc)
        live.files["https://cdn.test/low.m3u8"] = withAdvertisement("low")
        val quiet = mutableListOf<String>()
        val edge = switchOver(live, leftOut = { address, _ -> quiet += address })
        val cut = assertNotNull(edge.open(HlsVariantSwitch.PLAYLIST)).text()
        assertFalse("#EXT-X-ENDLIST" in cut, cut)
        assertEquals(listOf("https://kite-hls.invalid/segment/17.m4s"), cut.lines().filter { it.startsWith("https://") })
        assertEquals(2, assertNotNull(edge.runs()).playing)
        assertEquals(emptyList(), quiet)
    }

    private suspend fun MediaIo.bytes(): ByteArray = readWhole(this).also { close() }

    private suspend fun readWhole(reader: MediaIo): ByteArray {
        val out = ArrayList<Byte>()
        val chunk = ByteArray(4096)
        while (true) {
            val count = reader.read(chunk, 0, chunk.size)
            if (count < 0) break
            for (i in 0 until count) out += chunk[i]
        }
        return out.toByteArray()
    }

    /**
     * A live reload that takes up a variable, which the switch does not serve, gets the last
     * playlist it read, and the stream holds its variant until a reload reads whole (#720). The
     * reload threw, and the stream ended.
     */
    @Test
    fun aLiveReloadTheSwitchCannotServeGetsTheLastPlaylistItRead() = runTest {
        val stream = Stream(mutableMapOf())
        stream.files["https://cdn.test/low.m3u8"] = live("low", 10, 5)
        stream.files["https://cdn.test/high.m3u8"] = live("high", 10, 5)
        for (n in 10..20) {
            stream.files["https://cdn.test/low-$n.ts"] = "low $n"
            stream.files["https://cdn.test/high-$n.ts"] = "high $n"
        }
        val switch = switchOver(stream)
        val first = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()

        stream.files["https://cdn.test/low.m3u8"] = "#EXTM3U\n#EXT-X-VERSION:8\n#EXT-X-DEFINE:NAME=\"v\",VALUE=\"low\"\n" +
            live("low", 11, 5).removePrefix("#EXTM3U\n#EXT-X-VERSION:3\n").replace("low-", "{\$v}-")
        val reloaded = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertEquals(first, reloaded, "the reload it cannot serve gets the last playlist it read")
        assertEquals("low 12", assertNotNull(switch.open("https://kite-hls.invalid/segment/12.ts")).text())
        assertFalse(switch.request(1), "the stream moved on a playlist it could not read")

        stream.files["https://cdn.test/low.m3u8"] = live("low", 12, 5)
        val whole = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("segment/16.ts" in whole, "the next whole reload was not served: $whole")
        assertTrue(switch.request(1), "and the stream moves again")
    }

    private fun mp4Box(type: String, payload: ByteArray): ByteArray =
        byteArrayOf(0, 0, ((8 + payload.size) shr 8).toByte(), (8 + payload.size).toByte()) + type.encodeToByteArray() + payload

    /** An H.264 picture track whose configuration holds [sps], with NAL lengths of [lengthSize] bytes. */
    private fun pictures(id: Long, sps: Int, lengthSize: Int = 4): Fmp4.Track {
        val avcC = byteArrayOf(1, 0x64, 0, 0x1F, (0xFC or (lengthSize - 1)).toByte(), 0xE1.toByte(), 0, 2, 0x67, sps.toByte(), 1, 0, 1, 0x68)
        return Fmp4.Track(id, 15_360, "vide", "avc1", 0, 0, 0, mp4Box("avc1", ByteArray(78) + mp4Box("avcC", avcC)))
    }

    private fun track(id: Long, handler: String, entry: String, setup: Int = 0): Fmp4.Track =
        Fmp4.Track(id, 48_000, handler, entry, 0, 0, 0, mp4Box(entry, ByteArray(28) + mp4Box("conf", byteArrayOf(setup.toByte()))))

    @Test
    fun eachTrackOfAVariantIsWrittenForTheFirstInitializationsTrackOfItsKind() {
        val base = listOf(pictures(7, sps = 1), track(8, "soun", "mp4a"))
        val own = listOf(track(1, "soun", "mp4a"), pictures(2, sps = 2))
        val plans = assertNotNull(HlsVariantSwitch.plansFor(own, base))
        assertEquals(listOf(2L to 7L, 1L to 8L), plans.map { it.source.id to it.target.id }, "in the order of the first initialization")
        assertNotNull(HlsVariantSwitch.plansFor(base, base), "the first variant's own segments are written again too")
    }

    @Test
    fun noPlanIsMadeForTracksThatCannotStandInForTheFirstOnes() {
        val base = listOf(pictures(1, sps = 1), track(2, "soun", "mp4a"))
        assertNull(HlsVariantSwitch.plansFor(listOf(pictures(1, sps = 2)), base), "no sound where the stream began with sound")
        assertNull(HlsVariantSwitch.plansFor(listOf(pictures(1, sps = 2), pictures(2, sps = 3)), base), "two picture tracks")
        assertNull(HlsVariantSwitch.plansFor(listOf(pictures(1, sps = 2), track(2, "soun", "mp4a", setup = 9)), base), "sound set up another way")
        assertNull(HlsVariantSwitch.plansFor(listOf(pictures(1, sps = 2, lengthSize = 2), track(2, "soun", "mp4a")), base), "NAL lengths of another size")
        assertNull(HlsVariantSwitch.plansFor(listOf(pictures(1, sps = 2), track(2, "soun", "ac-3")), base), "sound in another codec")
        val titled = base + track(3, "subt", "stpp")
        assertNull(HlsVariantSwitch.plansFor(titled, titled), "a kind of track the switch does not write")
        val unknown = listOf(track(1, "vide", "mjpg"))
        assertNull(HlsVariantSwitch.plansFor(unknown, unknown), "pictures in a codec that is not known to take another size")
        assertNull(HlsVariantSwitch.plansFor(emptyList(), emptyList()), "an initialization that is not MP4 has no track")
    }

    /** An AV1 track whose `av1C` has [level] and the profile and bit depth bits [profile] and [depth]. */
    private fun av1(level: Int, profile: Int = 0, depth: Int = 0x0C): Fmp4.Track {
        val av1C = byteArrayOf(0x81.toByte(), ((profile shl 5) or level).toByte(), depth.toByte(), 0)
        return Fmp4.Track(1, 15_360, "vide", "av01", 0, 0, 0, mp4Box("av01", ByteArray(78) + mp4Box("av1C", av1C)))
    }

    /** A VP9 track whose `vpcC` has [level], [profile] and the bit depth and chroma byte [depth]. */
    private fun vp9(level: Int, profile: Int = 0, depth: Int = 0x82): Fmp4.Track {
        val vpcC = byteArrayOf(1, 0, 0, 0, profile.toByte(), level.toByte(), depth.toByte(), 1, 1, 1, 0, 0)
        return Fmp4.Track(1, 15_360, "vide", "vp09", 0, 0, 0, mp4Box("vp09", ByteArray(78) + mp4Box("vpcC", vpcC)))
    }

    @Test
    fun picturesWhoseKeyFramesStateTheirSizePairAcrossLevelsOfOneProfileAndBitDepth() {
        // An AV1 key frame holds a sequence header and a VP9 key frame its size, so nothing goes in band.
        assertNotNull(HlsVariantSwitch.plansFor(listOf(av1(level = 8)), listOf(av1(level = 0))), "AV1 at another level")
        assertNotNull(HlsVariantSwitch.plansFor(listOf(vp9(level = 31)), listOf(vp9(level = 11))), "VP9 at another level")
        assertNull(HlsVariantSwitch.plansFor(listOf(av1(level = 8, profile = 1)), listOf(av1(level = 0))), "AV1 in another profile")
        assertNull(HlsVariantSwitch.plansFor(listOf(av1(level = 8, depth = 0x4C)), listOf(av1(level = 0))), "AV1 in ten bits after eight")
        assertNull(HlsVariantSwitch.plansFor(listOf(vp9(level = 31, profile = 2)), listOf(vp9(level = 11))), "VP9 in another profile")
        assertNull(HlsVariantSwitch.plansFor(listOf(vp9(level = 31, depth = 0xA2)), listOf(vp9(level = 11))), "VP9 in ten bits after eight")
        assertNull(HlsVariantSwitch.plansFor(listOf(vp9(level = 31)), listOf(av1(level = 0))), "VP9 after AV1")
    }

    private fun mp4Vod(name: String, extra: String = "") = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        append(extra)
        append("#EXT-X-MAP:URI=\"$name-init.mp4\"\n")
        for (n in 0..2) append("#EXTINF:2.000000,\n$name-$n.m4s\n")
        append("#EXT-X-ENDLIST\n")
    }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** The IV of a key line that states none: the segment's number. */
    private fun numbered(sequence: Long) = ByteArray(16) { if (it < 8) 0 else (sequence ushr (8 * (15 - it))).toByte() }

    /**
     * Two fMP4 variants under AES-128 (#866): the low one with one key and the segment number as
     * its IV, the high one with another key and a stated IV. Each key line comes before the map, so
     * the initializations are encrypted too.
     */
    private fun encryptedLadder(): Stream {
        val stream = Stream(mutableMapOf())
        val lowKey = "0123456789abcdef".encodeToByteArray()
        val highKey = "fedcba9876543210".encodeToByteArray()
        val stated = hex("000102030405060708090a0b0c0d0e0f")
        stream.files["https://cdn.test/low.m3u8"] = mp4Vod("low", "#EXT-X-KEY:METHOD=AES-128,URI=\"low.key\"\n")
        stream.files["https://cdn.test/high.m3u8"] = mp4Vod("high", "#EXT-X-KEY:METHOD=AES-128,URI=\"high.key\",IV=0x000102030405060708090a0b0c0d0e0f\n")
        stream.bytes["https://cdn.test/low.key"] = lowKey
        stream.bytes["https://cdn.test/high.key"] = highKey
        stream.bytes["https://cdn.test/low-init.mp4"] = Aes128Cbc.encrypt(avcInit(1, 90_000, sps = 1), lowKey, numbered(7))
        stream.bytes["https://cdn.test/high-init.mp4"] = Aes128Cbc.encrypt(avcInit(1, 90_000, sps = 2), highKey, stated)
        for (n in 0..2) {
            val plain = Mp4Bytes.segment(1, n * 180_000L, count = 60, duration = 3_000)
            stream.bytes["https://cdn.test/low-$n.m4s"] = Aes128Cbc.encrypt(plain, lowKey, numbered(7L + n))
            stream.bytes["https://cdn.test/high-$n.m4s"] = Aes128Cbc.encrypt(plain, highKey, stated)
        }
        return stream
    }

    /**
     * Until the stream moves, an encrypted fMP4 stream reaches FFmpeg as the server sent it, with
     * its key lines, so FFmpeg decrypts it in C and the switch decrypts nothing (#866).
     */
    @Test
    fun anEncryptedMp4StreamPassesThroughUntilItMoves() = runTest {
        val stream = encryptedLadder()
        val decryptions = Aes128Cbc.decryptions
        val switch = switchOver(stream)
        val served = assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
        assertTrue("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.test/low.key\"" in served, served)
        assertContentEquals(stream.bytes.getValue("https://cdn.test/low-init.mp4"), assertNotNull(switch.open("https://kite-hls.invalid/init.mp4")).bytes())
        for (n in 0..2) {
            assertContentEquals(
                stream.bytes.getValue("https://cdn.test/low-$n.m4s"),
                assertNotNull(switch.open("https://kite-hls.invalid/segment/${7 + n}.m4s")).bytes(),
                "segment ${7 + n}",
            )
        }
        assertEquals(decryptions, Aes128Cbc.decryptions, "nothing was decrypted in Kotlin")
        assertFalse(stream.asked.any { it.endsWith(".key") }, "no key was read: ${stream.asked}")
    }

    /**
     * After a move, a segment of the other variant, under its own key, reaches FFmpeg encrypted
     * again under the key and IV of the playlist FFmpeg read, and written for the first
     * initialization (#866).
     */
    @Test
    fun aSegmentOfAVariantWithAnotherKeyIsEncryptedAgainForTheServedKey() = runTest {
        val stream = encryptedLadder()
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertNotNull(switch.open("https://kite-hls.invalid/segment/7.m4s")).close()
        assertTrue(switch.request(1), "the stream moves to the high variant")
        val served = assertNotNull(switch.open("https://kite-hls.invalid/segment/8.m4s")).bytes()
        assertFalse(served.contentEquals(stream.bytes.getValue("https://cdn.test/high-1.m4s")), "the high bytes were passed on")
        // FFmpeg decrypts it with the low key and the number 8 as the IV, which the served playlist names.
        val plain = Aes128Cbc.decrypt(served, "0123456789abcdef".encodeToByteArray(), numbered(8))
        val init = Aes128Cbc.decrypt(stream.bytes.getValue("https://cdn.test/low-init.mp4"), "0123456789abcdef".encodeToByteArray(), numbered(7))
        assertEquals(180_000L, firstDecode(plain, init), "the high variant's second segment, read against the first initialization")
        assertTrue(stream.asked.contains("https://cdn.test/high.key") && stream.asked.contains("https://cdn.test/low.key"))

        // A key that cannot be read makes a segment that cannot be written again.
        stream.bytes.remove("https://cdn.test/low.key")
        val keyless = switchOver(stream)
        assertNotNull(keyless.open(HlsVariantSwitch.PLAYLIST)).close()
        assertNotNull(keyless.open("https://kite-hls.invalid/segment/7.m4s")).close()
        assertFalse(keyless.request(1), "the first initialization cannot be read without its key")
    }

    @Test
    fun anMp4ChangeIsRefusedForAnInitializationThatIsNotMp4() = runTest {
        val stream = Stream(files())
        stream.files["https://cdn.test/low.m3u8"] = mp4Vod("low")
        stream.files["https://cdn.test/high.m3u8"] = mp4Vod("high")
        stream.files["https://cdn.test/low-init.mp4"] = "this is no MP4"
        stream.files["https://cdn.test/high-init.mp4"] = "nor is this"
        stream.files["https://cdn.test/low-0.m4s"] = "low 0"
        val switch = switchOver(stream)
        assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).close()
        assertFalse(switch.request(1), "no track can be read from the first initialization")
        assertTrue("https://cdn.test/low-init.mp4" in stream.asked, "which was read to find that out")
        assertEquals(0, switch.selected)
        assertEquals("low 0", assertNotNull(switch.open("https://kite-hls.invalid/segment/7.m4s")).text(), "the stream goes on as it was")
    }

    /** A choice made while the one before still loads its playlist moves the stream too (#1213). */
    @Test
    fun aSecondChoiceDuringTheFirstMovesInPlace() = runTest {
        for (newestLast in listOf(true, false)) {
            val files = files()
            val switch = HlsVariantSwitch(
                addresses = listOf("https://cdn.test/low.m3u8", "https://cdn.test/high.m3u8", "https://cdn.test/hevc.m3u8"),
                traits = List(3) { variant("BANDWIDTH=${it + 1},RESOLUTION=320x180,CODECS=\"avc1.42c00d,mp4a.40.2\"") },
                initial = 0,
                choose = { 0 },
                openAddress = { address ->
                    if ("high.m3u8" in address) kotlinx.coroutines.delay(1_000)
                    if ("hevc.m3u8" in address) kotlinx.coroutines.delay(if (newestLast) 1_000 else 100)
                    files[address]?.let { Text(it, address, mutableListOf()) }
                },
            )
            assertNotNull(switch.open(HlsVariantSwitch.PLAYLIST)).text()
            val first = async { switch.request(1) }
            kotlinx.coroutines.delay(300)
            val second = async { switch.request(2) }
            assertEquals(newestLast, first.await(), "the first choice moved the stream only when it came first")
            assertTrue(second.await(), "the second choice moved the stream in place")
            assertEquals("hevc 1", assertNotNull(switch.open("https://kite-hls.invalid/segment/8.ts")).text())
        }
    }

    /** A WebM stream writes the short codec names, and is a picture all the same (#1331). */
    @Test
    fun theShortNamesOfVp9AndVp8ArePictures() {
        val variant = variant("BANDWIDTH=1000000,CODECS=\"vp9,opus\"")
        assertFalse(variant.audioOnly)
        assertEquals("vp09", variant.videoCodec)
        assertEquals("vp08", variant("BANDWIDTH=1000000,CODECS=\"vp8\"").videoCodec)
        assertTrue(variant("BANDWIDTH=1000000,CODECS=\"opus\"").audioOnly)
        for ((name, decoder) in mapOf("vp9" to "vp9", "vp09.00.10.08" to "vp9", "avc1.640028" to "h264", "vvc1.1.L51" to "vvc")) {
            assertEquals(decoder, ffmpegDecoderForCodec(name))
        }
    }
}
