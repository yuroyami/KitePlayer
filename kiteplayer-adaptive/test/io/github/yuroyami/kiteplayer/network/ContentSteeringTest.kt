package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.dash.DashBaseUrl
import io.github.yuroyami.kiteplayer.network.dash.DashBaseUrls
import io.github.yuroyami.kiteplayer.network.dash.DashFailover
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.github.yuroyami.kiteplayer.network.dash.DashUrlPolicy
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The file a service steers its viewers with, and what a master playlist and a manifest say about it (#1426). */
class ContentSteeringTest {

    @Test
    fun aSteeringFileIsRead() {
        val file = assertNotNull(parseSteeringFile("""{"VERSION": 1, "TTL": 60, "RELOAD-URI": "next?s=1", "PATHWAY-PRIORITY": ["b", "a"], "X": {"y": [1]}}"""))
        assertEquals(listOf("b", "a"), file.pathways)
        assertEquals(60, file.ttlSeconds)
        assertEquals("next?s=1", file.reloadUri)
        for (wrong in listOf("", "<html>", "[]", "{}", """{"VERSION": 2, "PATHWAY-PRIORITY": ["a"]}""", """{"VERSION": 1}""")) {
            assertNull(parseSteeringFile(wrong), wrong)
        }
    }

    @Test
    fun aMasterKeepsTheQualitiesOfOneNetworkAndTheirPlacesOnTheOthers() {
        val master = listOf(
            "#EXTM3U",
            "#EXT-X-CONTENT-STEERING:SERVER-URI=\"/steer\",PATHWAY-ID=\"b\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"s-a\",NAME=\"en\",URI=\"a/en.m3u8\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"s-b\",NAME=\"en\",URI=\"b/en.m3u8\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"s-a\",PATHWAY-ID=\"a\"", "a/low.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2,AUDIO=\"s-a\",PATHWAY-ID=\"a\"", "a/high.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=1,AUDIO=\"s-b\",PATHWAY-ID=\"b\"", "b/low.m3u8",
            "#EXT-X-STREAM-INF:BANDWIDTH=2,AUDIO=\"s-b\",PATHWAY-ID=\"b\"", "b/high.m3u8",
        ).joinToString("\n")
        val steering = assertNotNull(hlsSteering(master))
        assertEquals("/steer", steering.server)
        assertEquals(listOf("b/low.m3u8", "b/high.m3u8"), keepOneHlsVariant(steering.master, null, null)?.addresses)
        assertEquals(
            listOf("b/low.m3u8" to listOf("a/low.m3u8"), "b/en.m3u8" to listOf("a/en.m3u8"), "b/high.m3u8" to listOf("a/high.m3u8")),
            steering.backups.map { it.primary to it.alternatives },
        )
        assertEquals(setOf(listOf("b", "a")), steering.backups.map { it.pathways }.toSet())
        // One network only, or no tag at all, leaves nothing to choose.
        assertNull(hlsSteering(master.replace("PATHWAY-ID=\"a\"", "PATHWAY-ID=\"b\"")))
        assertNull(hlsSteering(master.replace("#EXT-X-CONTENT-STEERING", "#EXT-X-OTHER")))
    }

    @Test
    fun aManifestNamesItsSteeringFileAndAPolicyMayRefuseIt() {
        fun manifest(steering: String, policy: DashUrlPolicy = DashUrlPolicy.Default) = DashManifestParser.parse(
            "<MPD type=\"static\" mediaPresentationDuration=\"PT6S\"><ContentSteering defaultServiceLocation=\"b a\">$steering</ContentSteering><Period/></MPD>",
            "https://one.test/film/a.mpd", policy,
        ).contentSteering
        assertEquals("https://one.test/steer", manifest("/steer")?.url)
        assertEquals(listOf("b", "a"), manifest("/steer")?.defaultServiceLocations)
        assertNull(manifest("file:///etc/hosts"))
        assertNull(manifest("https://two.test/steer", DashUrlPolicy(sameOriginOnly = true)))
    }

    @Test
    fun aDashReaderStartsAndMovesWhereTheServiceSays() = runTest {
        val set = DashBaseUrls("https://a.test/v/", listOf("a", "b").map { DashBaseUrl("https://$it.test/v/", serviceLocation = it) })
        val failover = DashFailover(listOf(set))
        suspend fun read() = failover.open("https://a.test/v/1.m4s") { it }
        failover.steer(listOf("c", "b", "a"))
        assertEquals("https://b.test/v/1.m4s", read())
        failover.steer(listOf("c"))
        assertEquals("https://b.test/v/1.m4s", read(), "an order that names nothing the manifest has moved the stream")
        failover.steer(listOf("a", "b"))
        assertEquals("https://a.test/v/1.m4s", read())
        // A Period met later starts there too.
        failover.update(listOf(set, DashBaseUrls("https://b.test/w/", listOf("b", "a").map { DashBaseUrl("https://$it.test/w/", serviceLocation = it) })))
        assertEquals("https://a.test/w/1.m4s", failover.open("https://b.test/w/1.m4s") { it })
    }

    @Test
    fun theServiceIsAskedAgainOnlyWhenItsAnswerRanOut() = runTest {
        var now = 0L
        var answer: String? = """{"VERSION": 1, "TTL": 10, "RELOAD-URI": "again?s=1", "PATHWAY-PRIORITY": ["b"]}"""
        val asked = ArrayList<String>()
        val orders = ArrayList<List<String>>()
        val steering = ContentSteering(
            address = "https://one.test/x/steer",
            prefix = "_HLS_",
            pathway = { "a b" },
            bitsPerSecond = { 4_000 },
            open = { address ->
                asked += address
                MediaIo.ofBytes(checkNotNull(answer) { "503" }.encodeToByteArray()).open()
            },
            steer = { orders += it },
            elapsedMicros = { now },
        )
        suspend fun settle(count: Int) = withContext(Dispatchers.Default) {
            withTimeout(5_000) { while (asked.size < count) delay(5) }
            delay(100)
        }
        steering.start()
        assertEquals(listOf("https://one.test/x/steer?_HLS_pathway=a%20b&_HLS_throughput=4000"), asked)
        now = 9_000_000
        steering.touch()
        settle(1)
        assertEquals(1, asked.size, "the answer still held")
        now = 10_000_000
        answer = null
        steering.touch()
        settle(2)
        assertEquals(2, asked.size)
        steering.touch()
        settle(2)
        assertEquals(2, asked.size, "a failed request was made again at once")
        now = 20_000_000
        answer = """{"VERSION": 1, "TTL": 10, "PATHWAY-PRIORITY": ["a"]}"""
        steering.touch()
        settle(3)
        // The fixture has no address of its own, so the reload address resolves against the one asked for.
        assertEquals("https://one.test/x/again?s=1&_HLS_pathway=a%20b&_HLS_throughput=4000", asked.last())
        assertEquals(listOf(listOf("b"), listOf("a")), orders)
        steering.close()
    }
}
