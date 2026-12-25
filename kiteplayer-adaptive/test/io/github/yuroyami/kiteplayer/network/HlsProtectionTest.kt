package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the key lines of a media playlist say, and which of them FFmpeg gets (#1514). */
class HlsProtectionTest {

    private val base = "https://cdn.test/film/v.m3u8"
    private val id = "9eb4050de44b4802932e27d75083e266"
    private val widevine = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,AAAA\",KEYID=0x${id.uppercase()},KEYFORMAT=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\""
    private val playReady = "#EXT-X-KEY:METHOD=SAMPLE-AES-CTR,URI=\"data:text/plain;base64,BBBB\",KEYFORMAT=\"com.microsoft.playready\""
    private val fairPlay = "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\""
    private val aes = "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.test/key\""
    private val none = "#EXT-X-KEY:METHOD=NONE"

    private fun media(vararg lines: String) = (listOf("#EXTM3U", "#EXT-X-TARGETDURATION:2") + lines).joinToString("\n") + "\n"
    private fun read(text: String) = checkNotNull(readHlsProtection(text, base))

    @Test
    fun threeSystemsInOneGroupBecomeOneLine() {
        val read = read(media("#EXT-X-MAP:URI=\"init.mp4\"", widevine, playReady, fairPlay, "#EXTINF:2,", "0.m4s", "#EXTINF:2,", "1.m4s"))
        assertEquals(media("#EXT-X-MAP:URI=\"init.mp4\"", none, "#EXTINF:2,", "0.m4s", "#EXTINF:2,", "1.m4s"), read.playlist())
        val part = read.parts.single()
        assertEquals("Widevine", part.system)
        assertEquals(listOf(id), part.keyIds)
        assertEquals(HlsProtection.InitMap("https://cdn.test/film/init.mp4", 0, null, false), part.map)
        assertTrue(read.declared)
        assertFalse(part.readable)
    }

    @Test
    fun aLineThatFFmpegReadsStaysAlone() {
        val read = read(media(widevine, aes, fairPlay, "#EXTINF:2,", "0.ts"))
        assertEquals(media(aes, "#EXTINF:2,", "0.ts"), read.playlist())
        assertTrue(read.parts.single().readable)
    }

    @Test
    fun theLastOfTwoGroupsWithNoSegmentBetweenCounts() {
        assertEquals("Widevine", read(media(none, widevine, "#EXTINF:2,", "0.m4s")).parts.single().system)
        assertNull(read(media(widevine, none, "#EXTINF:2,", "0.m4s")).parts.single().system)
    }

    @Test
    fun aProtectedPartStartsWhereItsFirstSegmentDoes() {
        val text = media(
            "#EXT-X-MAP:URI=\"all.mp4\",BYTERANGE=\"800\"", "#EXTINF:4,", "#EXT-X-BYTERANGE:100@800", "all.mp4", "#EXTINF:4.5,", "1.m4s",
            "#EXT-X-DISCONTINUITY", widevine, "#EXT-X-MAP:URI=\"other.mp4\"", "#EXTINF:2,", "2.m4s", "#EXTINF:2,", "3.m4s", "#EXT-X-ENDLIST",
        )
        val read = read(text)
        assertEquals(listOf<Pair<Long, String?>>(0L to null, 8_500_000L to "Widevine"), read.parts.map { it.startMicros to it.system })
        assertEquals(HlsProtection.InitMap("https://cdn.test/film/all.mp4", 0, 800, false), read.parts[0].map)
        assertTrue(read.ended)
        assertEquals(
            media("#EXT-X-MAP:URI=\"all.mp4\",BYTERANGE=\"800\"", "#EXTINF:4,", "#EXT-X-BYTERANGE:100@800", "all.mp4", "#EXTINF:4.5,", "1.m4s", "#EXT-X-ENDLIST"),
            read.playlist(untilMicros = read.parts[1].startMicros),
        )
    }

    @Test
    fun aClearPlaylistStaysAsItIsAndAMasterIsNone() {
        val clear = media(aes, "#EXTINF:2,", "0.ts", "#EXT-X-ENDLIST")
        assertEquals(clear, read(clear).playlist())
        assertFalse(read(clear).declared)
        assertNull(readHlsProtection("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n", base))
    }

    @Test
    fun aMasterLosesOnlyTheSessionKeysOfRightsManagement() {
        val session = widevine.replace("EXT-X-KEY", "EXT-X-SESSION-KEY")
        val plain = aes.replace("EXT-X-KEY", "EXT-X-SESSION-KEY")
        assertEquals("#EXTM3U\n$plain\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8", withoutProtectedSessionKeys("#EXTM3U\n$session\n$plain\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8"))
    }
}
