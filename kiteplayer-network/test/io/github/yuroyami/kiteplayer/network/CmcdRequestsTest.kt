@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.CmcdConfig
import io.github.yuroyami.kiteplayer.CmcdKey
import io.github.yuroyami.kiteplayer.CmcdPlacement
import io.github.yuroyami.kiteplayer.spi.CmcdPlayback
import io.github.yuroyami.kiteplayer.spi.CmcdSession
import io.ktor.client.request.HttpRequestBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The data of CTA-5004, its keys, their order and their spelling (#1578). */
class CmcdRequestsTest {
    private val root = "https://cdn.example.com/film"

    private fun requests(
        placement: CmcdPlacement = CmcdPlacement.Headers,
        contentId: String? = "film-1",
        keys: Set<CmcdKey> = CmcdKey.entries.toSet(),
        playback: () -> CmcdPlayback? = { CmcdPlayback(21_349_000, isWaiting = false, speed = 1.0, stalls = 0) },
    ) = CmcdRequests(CmcdSession(CmcdConfig(placement = placement, keys = keys), contentId, "6e2fb550-c457-11e9-bb97-0800200c9a66", playback))

    private fun CmcdData.headers(): Map<String, String> =
        HttpRequestBuilder().also(::send).headers.build().entries().associate { it.key to it.value.single() }

    private fun CmcdRequests.learnFilm() {
        playlist(
            "$root/master.m3u8", "$root/master.m3u8",
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="en",URI="en/list.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3200400,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="sound"
            720/list.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,AUDIO="sound"
            1080/list.m3u8
            """.trimIndent(),
        )
        playlist(
            "$root/720/list.m3u8", "$root/720/list.m3u8",
            """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="../key.bin"
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.004,
            one.m4s
            #EXTINF:4.0,
            ../other/two.m4s
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
    }

    /** A low-latency playlist is asked for at another address each time (review of #1578). */
    @Test
    fun aPartOfALowLatencyStreamSaysWhatItIs() {
        val requests = requests()
        requests.learnFilm()
        for (part in 1..3) {
            val address = "$root/720/list.m3u8?_HLS_msn=$part&_HLS_part=0"
            requests.playlist(address, address, "#EXTM3U\n#EXTINF:4.0,\ns$part.m4s\n")
        }
        val now = requests.data("$root/720/s3.m4s", 0, isItem = false, bitsPerSecond = null).headers()["CMCD-Object"].orEmpty()
        assertTrue("br=3200" in now && "tb=6000" in now && "ot=v" in now, now)
        val old = requests.data("$root/720/s1.m4s", 0, isItem = false, bitsPerSecond = null).headers()["CMCD-Object"].orEmpty()
        assertTrue("br=" !in old, "an old playlist is kept: $old")
    }

    @Test
    fun aSegmentSaysWhatItIs() {
        val requests = requests()
        requests.learnFilm()
        val headers = requests.data("$root/720/one.m4s", 0, isItem = false, bitsPerSecond = 25_430_000).headers()
        assertEquals(
            mapOf(
                "CMCD-Object" to "br=3200,d=4004,ot=v,tb=6000",
                "CMCD-Request" to "bl=21300,dl=21300,mtp=25400,nor=\"..%2Fother%2Ftwo.m4s\"",
                "CMCD-Session" to "cid=\"film-1\",sf=h,sid=\"6e2fb550-c457-11e9-bb97-0800200c9a66\",st=v",
            ),
            headers,
        )
    }

    @Test
    fun listsKeysAndInitializationsSayWhatTheyAre() {
        val requests = requests()
        fun kindOf(path: String) = requests.data("$root/$path", 0, isItem = path == "master.m3u8", bitsPerSecond = null).headers()["CMCD-Object"]
        assertEquals("ot=m", kindOf("master.m3u8"))
        requests.learnFilm()
        assertEquals("ot=m", kindOf("en/list.m3u8"))
        assertEquals("ot=k", kindOf("key.bin"))
        assertEquals("ot=i", kindOf("720/init.mp4"))
        assertEquals("d=4000,ot=v,br=3200,tb=6000".split(',').sorted().joinToString(","), kindOf("other/two.m4s"))
        assertNull(kindOf("unknown.bin"))
    }

    @Test
    fun theQueryHoldsEverythingInOrderAndComesOffAgain() {
        val requests = requests(CmcdPlacement.Query, keys = setOf(CmcdKey.SessionId, CmcdKey.BufferLength, CmcdKey.ContentId, CmcdKey.Startup)) {
            CmcdPlayback(0, isWaiting = true, speed = 1.0, stalls = 0)
        }
        for ((plain, sign, fragment) in listOf(Triple("$root/a.mp4", "?", ""), Triple("$root/a.mp4?sig=x%2By", "&", ""), Triple("$root/a.mp4", "?", "#t=3"))) {
            val told = requests.data(plain + fragment, 0, isItem = true, bitsPerSecond = null)
            assertEquals(
                "$plain${sign}CMCD=bl%3D0%2Ccid%3D%22film-1%22%2Csid%3D%226e2fb550-c457-11e9-bb97-0800200c9a66%22%2Csu$fragment", told.uri,
            )
            assertEquals(emptyMap(), told.headers())
            assertEquals(plain + fragment, requests.plain(told.uri))
        }
        assertEquals("$root/a.mp4?b=1", requests.plain("$root/a.mp4?CMCD=su&b=1"))
        assertEquals("$root/a.mp4?CMCD=mine", requests.data("$root/a.mp4?CMCD=mine", 0, isItem = true, bitsPerSecond = null).uri)
    }

    @Test
    fun aStallIsToldOnceAndAnIdIsQuoted() {
        var stalls = 0L
        val requests = requests(contentId = "a\"b\\c") { CmcdPlayback(8_000_000, isWaiting = stalls > 0, speed = 1.25, stalls = stalls) }
        fun status() = requests.data("$root/a.mp4", 0, isItem = true, bitsPerSecond = null).headers()
        assertNull(status()["CMCD-Status"])
        stalls = 1
        val told = status()
        assertEquals("bs", told["CMCD-Status"])
        assertEquals("bl=8000,dl=6400,su", told["CMCD-Request"])
        assertEquals("cid=\"a\\\"b\\\\c\",pr=1.25,sid=\"6e2fb550-c457-11e9-bb97-0800200c9a66\"", told["CMCD-Session"])
        assertNull(status()["CMCD-Status"])
    }

    @Test
    fun byteRangesNameTheNextRange() {
        val requests = requests()
        requests.playlist(
            "$root/list.m3u8", "$root/list.m3u8",
            "#EXTM3U\n#EXTINF:2,\n#EXT-X-BYTERANGE:1000@0\nall.ts\n#EXTINF:3,\n#EXT-X-BYTERANGE:500\nall.ts\n#EXTINF:1,\n#EXT-X-BYTERANGE:10@0\nend.ts\n",
        )
        fun at(from: Long) = requests.data("$root/all.ts", from, isItem = false, bitsPerSecond = null).headers()
        assertEquals("bl=21300,dl=21300,nrr=\"1000-1499\"", at(0)["CMCD-Request"])
        assertEquals("d=3000,ot=av", at(1_000)["CMCD-Object"])
        assertEquals("bl=21300,dl=21300,nor=\"end.ts\",nrr=\"0-9\"", at(1_000)["CMCD-Request"])
        assertEquals("l", at(0)["CMCD-Session"]!!.substringAfter("st="))
    }

    @Test
    fun aRelativePathLeadsBackToTheAddress() {
        for ((from, to, path) in listOf(
            Triple("https://a/b/c/d.ts", "https://a/b/c/e.ts?x=1", "e.ts?x=1"),
            Triple("https://a/b/c/d.ts?q=/", "https://a/b/e.ts", "../e.ts"),
            Triple("https://a/d.ts", "https://a/b/c/e.ts", "b/c/e.ts"),
            Triple("https://a/x/y/d.ts", "https://a/b/e.ts", "../../b/e.ts"),
        )) {
            assertEquals(path, relative(from, to))
            assertEquals(to, resolveReference(from, path).first())
        }
        assertNull(relative("https://a/b.ts", "https://c/b.ts"))
    }
}
