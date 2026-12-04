package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The network module reads HLS playlists through kiteplayer-adaptive, with no dependency on the
 * FFmpeg backend (#1006). Downloads and the live work read playlists here.
 */
class HlsPlaylistReachTest {

    @Test
    fun theNetworkModuleReadsAMasterAndAMediaPlaylist() {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nlow.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720\nhigh.m3u8\n"
        val kept = assertNotNull(keepOneHlsVariant(master, maxBitrate = 1_000_000, maxVideoHeight = null))
        assertEquals(listOf("low.m3u8", "high.m3u8"), kept.addresses)
        assertEquals(0, kept.chosen)

        val media = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:4\n#EXT-X-PROGRAM-DATE-TIME:2026-10-07T21:34:00Z\n" +
            "#EXTINF:2.0,\na.ts\n#EXTINF:2.0,\nb.ts\n#EXT-X-ENDLIST\n"
        val read = assertNotNull(readSwitchablePlaylist(media, "https://cdn.test/hls/low.m3u8", "init", "segment/"))
        assertEquals(listOf("https://cdn.test/hls/a.ts", "https://cdn.test/hls/b.ts"), read.segments.map { it.address })
        assertEquals(listOf(4L, 5L), read.segments.map { it.sequence })
        val dated = assertNotNull(readDatedPlaylist(media, "https://cdn.test/hls/low.m3u8"))
        assertEquals(2_000_000L, dated.segments[1].dateMicros!! - dated.segments[0].dateMicros!!)
    }
}
