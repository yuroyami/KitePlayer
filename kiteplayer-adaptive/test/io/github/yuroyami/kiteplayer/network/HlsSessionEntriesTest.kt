package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.HlsSessionData
import kotlin.test.Test
import kotlin.test.assertEquals

/** `EXT-X-SESSION-DATA` of a main playlist (#1590). */
class HlsSessionEntriesTest {

    @Test
    fun eachEntryIsReadWithTheVariablesFilledIn() {
        val master = """
            #EXTM3U
            #EXT-X-DEFINE:NAME="host",VALUE="data.test"
            #EXT-X-DEFINE:QUERYPARAM="show"
            #EXT-X-SESSION-DATA:DATA-ID="com.test.title",VALUE="A film, part {${'$'}show}",LANGUAGE="en"
            #EXT-X-SESSION-DATA:DATA-ID="com.test.title",VALUE="Un film",LANGUAGE="fr"
            #EXT-X-SESSION-DATA:DATA-ID="com.test.lyrics",URI="lyrics.json"
            #EXT-X-SESSION-DATA:DATA-ID="com.test.art",URI="https://{${'$'}host}/art",FORMAT=RAW
            #EXT-X-SESSION-DATA:DATA-ID="com.test.nothing"
            #EXT-X-SESSION-DATA:VALUE="no id"
            #EXT-X-STREAM-INF:BANDWIDTH=100
            low.m3u8
        """.trimIndent()
        assertEquals(
            listOf(
                HlsSessionData("com.test.title", "A film, part 7", "en"),
                HlsSessionData("com.test.title", "Un film", "fr"),
                HlsSessionData("com.test.lyrics", uri = "https://cdn.test/a/lyrics.json"),
                HlsSessionData("com.test.art", uri = "https://data.test/art", format = "RAW"),
            ),
            hlsSessionData(master, "https://cdn.test/a/master.m3u8?show=7"),
        )
        assertEquals(emptyList(), hlsSessionData("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100\nlow.m3u8\n", "https://cdn.test/a.m3u8"))
    }
}
