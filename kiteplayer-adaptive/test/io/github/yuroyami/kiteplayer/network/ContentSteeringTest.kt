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
        // One network is enough, because the service can add others (#1583).
        val alone = assertNotNull(hlsSteering(master.lines().filterNot { "\"s-a\"" in it || it.startsWith("a/") }.joinToString("\n")))
        assertEquals(listOf("b/low.m3u8", "b/en.m3u8", "b/high.m3u8"), alone.backups.map { it.primary })
        assertNull(hlsSteering(master.replace("#EXT-X-CONTENT-STEERING", "#EXT-X-OTHER")))
    }

    private fun clones(text: String) = assertNotNull(parseSteeringFile("""{"VERSION": 1, "PATHWAY-PRIORITY": ["x"], "PATHWAY-CLONES": [$text]}""")).clones

    /** The example of the HLS specification, 9.13, and the addresses it gives for it (#1583). */
    @Test
    fun aCloneGivesTheAddressesOfTheSpecification() {
        val clone = clones(
            """{"BASE-ID": "CDN-A", "ID": "CDN-A-CLONE", "URI-REPLACEMENT": {"HOST": "backup2.example.com", "PARAMS": {"token": "dkfs1239414"},
            "PER-RENDITION-URIS": {"Audio-37262": "https://q.example.com/video12/eng.m3u8"}}}""",
        ).single()
        fun playlist(address: String, id: String, rendition: Boolean) = clone.playlist("https://example.com/videos/$address", id, rendition)
        assertEquals("https://backup2.example.com/videos/video12/low/video.m3u8?token=dkfs1239414", playlist("video12/low/video.m3u8", "Video-128", false))
        assertEquals("https://backup2.example.com/videos/video12/hi/video.m3u8?token=dkfs1239414", playlist("video12/hi/video.m3u8", "Video-768", false))
        assertEquals("https://q.example.com/video12/eng.m3u8", playlist("video12/eng.m3u8", "Audio-37262", true))
        // The id of a rendition is not the id of a variant.
        assertEquals("https://backup2.example.com/videos/a.m3u8?token=dkfs1239414", playlist("a.m3u8", "Audio-37262", false))
    }

    @Test
    fun aCloneSetsItsQueryValuesAndKeepsAPortButNoLogin() {
        fun moved(rules: String, address: String) = clones("""{"BASE-ID": "a", "ID": "b", "URI-REPLACEMENT": {$rules}}""").single().address(address)
        val params = """"PARAMS": {"z": "1", "b": "2", "": "3", "n": 4}"""
        assertEquals("https://a.test/v?x=1&b=2&z=1", moved(params, "https://a.test/v?b=9&x=1#t"))
        assertEquals("https://two.test:8443/v?x=1", moved(""""HOST": "two.test"""", "https://me:secret@one.test:8443/v?x=1"))
        assertEquals("https://two.test:1/v", moved(""""HOST": "two.test:1"""", "https://one.test:8443/v"))
        assertEquals("https://two.test", moved(""""HOST": "two.test"""", "https://[::1]"))
        for (wrong in listOf("""{"ID": "b"}""", """{"BASE-ID": "a", "ID": "b"}""", """{"BASE-ID": "a", "ID": "b", "URI-REPLACEMENT": {"HOST": "x/y"}}""", "3")) {
            assertEquals(1, clones("""$wrong, {"BASE-ID": "a", "ID": "c", "URI-REPLACEMENT": {}}""").size, wrong)
        }
    }

    /** A manifest with one location goes to a clone of it, then to a clone of the clone (#1583). */
    @Test
    fun aDashReaderReadsFromAClonedNetwork() = runTest {
        val manifest = DashManifestParser.parse(
            "<MPD type=\"static\" mediaPresentationDuration=\"PT6S\"><BaseURL serviceLocation=\"a\">https://a.test/v/</BaseURL>" +
                "<ContentSteering>/steer</ContentSteering><Period/></MPD>",
            "https://one.test/film/a.mpd", DashUrlPolicy.Default,
        )
        val failover = DashFailover(manifest.alternativeBaseUrls)
        suspend fun read() = failover.open("https://a.test/v/1.m4s?q=1") { it }
        assertEquals("https://a.test/v/1.m4s?q=1", read())
        val made = clones(
            """{"BASE-ID": "nowhere", "ID": "x", "URI-REPLACEMENT": {"HOST": "x.test"}},
            {"BASE-ID": "a", "ID": "b", "URI-REPLACEMENT": {"HOST": "b.test", "PARAMS": {"t": "1"}}},
            {"BASE-ID": "b", "ID": "c", "URI-REPLACEMENT": {"HOST": "c.test", "PARAMS": {"u": "2"}}}""",
        )
        failover.steer(listOf("x", "b", "a"), made)
        assertEquals("https://b.test/v/1.m4s?q=1&t=1", read())
        assertEquals("b", failover.serviceLocation())
        failover.steer(listOf("c", "b", "a"), made)
        assertEquals("https://c.test/v/1.m4s?q=1&t=1&u=2", read())
        // The next file no longer has the clone.
        failover.steer(listOf("a"))
        assertEquals("https://a.test/v/1.m4s?q=1", read())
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
            steer = { order, _ -> orders += order },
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
