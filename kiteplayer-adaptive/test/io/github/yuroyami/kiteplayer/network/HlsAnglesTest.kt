package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.CameraAngle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** How the cameras of a master playlist become variants, each with its camera (#1592). */
class HlsAnglesTest {
    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="low",NAME="Main",DEFAULT=YES
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="low",NAME="Goal",LANGUAGE="en",CHARACTERISTICS="com.example.near,com.example.goal",URI="low/goal.m3u8"
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="high",NAME="Main",DEFAULT=YES,URI="high/main.m3u8"
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="high",NAME="Goal",LANGUAGE="en",URI="high/goal.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,STABLE-VARIANT-ID="one",VIDEO="low"
        low/main.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720,VIDEO="high"
        high/main.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS="mp4a.40.2"
        sound.m3u8
    """.trimIndent()

    private fun kept(text: String, wanted: Int? = null) = assertNotNull(keepOneHlsVariant(text, null, null, wanted))

    @Test
    fun anotherCameraIsMoreVariantsAfterTheOthers() {
        val kept = kept(withHlsAngles(master))
        assertEquals(listOf("low/main.m3u8", "high/main.m3u8", "sound.m3u8", "low/goal.m3u8", "high/goal.m3u8"), kept.addresses)
        assertEquals(listOf<Int?>(0, 0, 0, 1, 1), kept.variants.map { it.angle })
        assertEquals(listOf(900_000L, 3_000_000L, 64_000L, 900_000L, 3_000_000L), kept.variants.map { it.bandwidth })
        assertEquals("one", kept.variants[0].attributes["STABLE-VARIANT-ID"])
        assertEquals(null, kept.variants[3].attributes["STABLE-VARIANT-ID"])
        assertEquals(
            listOf(CameraAngle(0, "Main"), CameraAngle(1, "Goal", "en", listOf("com.example.near", "com.example.goal"))),
            hlsCameraAngles(kept.variants),
        )
    }

    @Test
    fun theFirstCameraPlaysUntilAnotherIsAskedFor() {
        val text = withHlsAngles(master)
        assertEquals(1, kept(text).chosen)
        val goal = kept(text, wanted = 4)
        assertEquals(4, goal.chosen)
        assertTrue("high/goal.m3u8" in goal.playlist && "main.m3u8" !in goal.playlist && "TYPE=VIDEO" !in goal.playlist, goal.playlist)
        assertEquals(emptyList(), goal.backups)
    }

    @Test
    fun aPlaylistOfVeryManyCamerasIsCut() {
        val many = buildString {
            append("#EXTM3U\n")
            repeat(3_000) { append("#EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID=\"v\",NAME=\"c$it\",URI=\"c$it.m3u8\"\n") }
            repeat(3_000) { append("#EXT-X-STREAM-INF:BANDWIDTH=1000,VIDEO=\"v\",AUDIO=\"a$it\"\nm$it.m3u8\n") }
        }
        val text = withHlsAngles(many)
        assertTrue(text.length < many.length * 2, "${text.length}")
        assertEquals(3_400, hlsVariants(hlsLines(text)).size)
    }

    @Test
    fun aPlaylistWithOneCameraStaysAsItIs() {
        val one = master.lines().filter { "Goal" !in it }.joinToString("\n")
        assertEquals(one, withHlsAngles(one))
        assertEquals("#EXTM3U\n#EXTINF:2,\na.ts\n", withHlsAngles("#EXTM3U\n#EXTINF:2,\na.ts\n"))
        assertEquals(withHlsAngles(master), withHlsAngles(withHlsAngles(master)))
        assertEquals(emptyList(), hlsCameraAngles(kept(one).variants))
    }
}
