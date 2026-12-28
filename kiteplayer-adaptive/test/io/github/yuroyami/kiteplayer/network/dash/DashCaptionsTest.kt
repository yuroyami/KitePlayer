@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.hlsClosedCaptions
import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The closed captions that a manifest or a main playlist names, with their languages (#1643). */
class DashCaptionsTest {
    private val cea608 = "urn:scte:dash:cc:cea-608:2015"
    private val cea708 = "urn:scte:dash:cc:cea-708:2015"

    private fun languages(scheme: String, value: String) = DashCaptions.read(scheme, value).map { it.number to it.language }

    @Test
    fun eachFormOfTheValueIsRead() {
        assertEquals(listOf(1 to "eng", 3 to "spa"), languages(cea608, "CC1=eng;CC3=spa"))
        assertEquals(listOf(1 to "eng", 3 to "spa"), languages(cea608, "eng;spa"))
        assertEquals(listOf(1 to "eng", 2 to "deu", 3 to "swe"), languages(cea608, "eng;deu;swe"))
        assertEquals(listOf(3 to null), languages(cea608, "CC3"))
        assertEquals(listOf(1 to "eng", 2 to "spa"), languages(cea708, "eng;spa"))
        assertEquals(
            listOf(CaptionServiceInfo(true, 1, "eng"), CaptionServiceInfo(true, 2, "spa", easyReader = true, wide = true)),
            DashCaptions.read(cea708, "1=lang:eng;2=lang:spa,war:1,er:1"),
        )
        assertEquals(emptyList(), languages("urn:other", "eng"))
        assertEquals(emptyList(), languages(cea708, "x=lang:eng;64=lang:eng"))
    }

    @Test
    fun theStandInForAManifestNamesBothServices() {
        val manifest = DashManifestParser.parse(
            """
            <MPD type="static" mediaPresentationDuration="PT8S" profiles="urn:mpeg:dash:profile:isoff-live:2011"><Period>
              <AdaptationSet contentType="video" mimeType="video/mp4" codecs="avc1.64001f">
                <Accessibility schemeIdUri="$cea708" value="1=lang:eng;2=lang:spa,er:1,war:1"/>
                <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="v.mp4" duration="4" timescale="1"/>
                <Representation id="v" bandwidth="1000000" width="640" height="360"/>
              </AdaptationSet>
            </Period></MPD>
            """.trimIndent(),
            "https://example.com/film.mpd",
        )
        val master = DashHls.presentation(manifest.periods.single()).master
        assertEquals(
            listOf(CaptionServiceInfo(true, 1, "eng", "SERVICE1"), CaptionServiceInfo(true, 2, "spa", "SERVICE2", easyReader = true, wide = true)),
            hlsClosedCaptions(master, "https://example.com/film.m3u8"),
        )
        assertTrue("CLOSED-CAPTIONS=\"cc\"" in master.lines().first { it.startsWith("#EXT-X-STREAM-INF") }, master)
    }

    @Test
    fun aMainPlaylistNamesItsChannels() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="c",NAME="English",LANGUAGE="en",INSTREAM-ID="CC1"
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="c",NAME="Español",LANGUAGE="es",INSTREAM-ID="SERVICE2",CHARACTERISTICS="public.easy-to-read"
            #EXT-X-MEDIA:TYPE=CLOSED-CAPTIONS,GROUP-ID="c",NAME="x",INSTREAM-ID="CC5"
            #EXT-X-STREAM-INF:BANDWIDTH=1000,CLOSED-CAPTIONS="c"
            v.m3u8
        """.trimIndent()
        assertEquals(
            listOf(CaptionServiceInfo(false, 1, "en", "English"), CaptionServiceInfo(true, 2, "es", "Español", easyReader = true)),
            hlsClosedCaptions(text, "https://example.com/a.m3u8"),
        )
    }
}
