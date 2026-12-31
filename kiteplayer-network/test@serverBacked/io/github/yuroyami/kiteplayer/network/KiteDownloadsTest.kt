@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.DownloadRefusal
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaPart
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.StoredAddressRule
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.ThumbnailSource
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.github.yuroyami.kiteplayer.network.dash.DashDownloads
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** [KiteDownloads] against a local server, with the files of the store in memory (#680, #1341). */
class KiteDownloadsTest {

    private val server = FileServer()
    private val files = MemoryStoreFiles()
    private val store = openStore()

    @AfterTest
    fun cleanup() {
        store.close()
        server.close()
    }

    private fun openStore(): SegmentStore = assertNotNull(directorySegmentStore(files, "/downloads", Long.MAX_VALUE))

    private fun item(path: String, headers: Map<String, String> = emptyMap()) = MediaItem(server.root + path, headers = headers)

    private suspend fun download(item: MediaItem, selection: DownloadSelection = DownloadSelection()): DownloadProgress =
        KiteDownloads.download(item, selection, store).last()

    /** The whole of [path] as an offline player reads it, which fails for what is not stored. */
    private suspend fun offline(path: String, item: MediaItem): ByteArray {
        val downloads = Downloads(store, offline = true, item.uri)
        val io = KtorMediaIo.open(server.root + path, null, item.headers, HttpReaderPolicy(), redirects = null, downloads = downloads)
        try {
            var out = ByteArray(0)
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = io.read(buffer, 0, buffer.size)
                if (count < 0) return out
                out += buffer.copyOf(count)
            }
        } finally {
            io.close()
        }
    }

    /** The files that the store holds now. */
    private fun kept(): Set<String> = files.files.keys.filter { "/v1/" in it }.toSet()

    /** Says where two files part. The runner itself runs out of memory over a message with both of them in it. */
    private fun assertSameBytes(expected: ByteArray, actual: ByteArray, what: String = "the file") {
        if (expected.contentEquals(actual)) return
        val at = expected.indices.firstOrNull { it >= actual.size || expected[it] != actual[it] } ?: expected.size
        fail("$what has ${actual.size} of ${expected.size} bytes and another one at $at")
    }

    private fun playlist(vararg segments: String) =
        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n" + segments.joinToString("") { "#EXTINF:4,\n$it\n" } + "#EXT-X-ENDLIST\n"

    @Test
    fun aDownloadPlaysOfflineWithAnotherToken() = runBlocking {
        server.put("/film.m3u8", playlist("seg-1.ts"))
        server.put("/seg-1.ts", ByteArray(100))
        fun film(vararg headers: Pair<String, String>) = item("/film.m3u8", mapOf(*headers))
        val first = film("Authorization" to "Bearer ONE")
        assertTrue(download(first).finished)
        for (later in listOf(first, film("Authorization" to "Bearer TWO"), film("Cookie" to "session=3"), film())) {
            assertEquals(playlist("seg-1.ts"), offline("/film.m3u8", later).decodeToString())
            assertEquals(100, offline("/seg-1.ts", later).size)
        }
        server.take()
        assertTrue(download(film("Authorization" to "Bearer TWO")).finished)
        assertEquals(emptyList(), server.take(), "the second token fetched everything again")
        KiteDownloads.remove(film(), store)
        assertEquals(emptySet(), kept(), "files stayed after the removal")
    }

    /** The proxy knows the host of the film, and nobody else does, so a request past it would fail (#1528). */
    @Test
    fun aDownloadAsksForEverythingThroughTheProxy() = runBlocking {
        server.put("/film.m3u8", playlist("seg-1.ts", "seg-2.ts"))
        for (part in 1..2) server.put("/seg-$part.ts", ByteArray(100 * part))
        val host = "origin.kite.test"
        for ((username, password) in listOf(null to null, "ana" to "s3cret", "ana" to "wrong")) {
            val works = username == null || clientSendsProxyLogin && password == "s3cret"
            TestProxy(mapOf("$host:80" to server.root.substringAfterLast(':').toInt()), username, password.takeIf { it != "wrong" } ?: "s3cret").use { proxy ->
                val setting = NetworkProxy("http://127.0.0.1:${proxy.port}", username, password)
                val film = MediaItem("http://$host/film.m3u8")
                val managed = MediaItem("http://$host/film.m3u8?managed")
                val outcome = runCatching { KiteDownloads.download(film, store = store, proxy = setting).last() }
                assertEquals(works, outcome.getOrNull()?.finished == true, "$username: $outcome")
                val manager = KiteDownloadManager(store, DownloadRules(keepFreeBytes = 0, maxRetries = 0), { DownloadConditions(online = true) }, proxy = setting)
                manager.add(DownloadRequest("managed", managed.uri))
                manager.runUntilDone()
                assertEquals(works, manager.downloads.value.single().status == DownloadStatus.Finished)
                if (username != null && !clientSendsProxyLogin) {
                    assertIs<PlaybackError.ConfigurationInvalid>(assertIs<PlaybackException>(outcome.exceptionOrNull()).error)
                    assertEquals(emptyList(), proxy.log)
                }
                val carried = proxy.carried.map { it.substringAfter(host) }.filter { "GET" !in it }.map { it.substringBefore('?') }
                assertEquals(server.take().sorted(), carried.sorted(), "a request came past the proxy")
                if (!works) assertEquals(emptyList(), carried)
                if (!works) assertFalse("wrong" in outcome.exceptionOrNull().toString())
                manager.remove("managed")
                KiteDownloads.remove(film, store)
            }
        }
    }

    private fun bytes(count: Int, seed: Int = 0) = ByteArray(count) { ((it * 31) xor (it shr 9) xor seed).toByte() }

    /** A playlist whose segments are ranges of the one file `/film.mp4`. */
    private fun serveOneFile(film: ByteArray, tag: String?) {
        val half = film.size / 2
        server.put(
            "/film.m3u8",
            "#EXTM3U\n#EXT-X-VERSION:4\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\n#EXT-X-BYTERANGE:$half@0\nfilm.mp4\n" +
                "#EXTINF:4,\n#EXT-X-BYTERANGE:$half@$half\nfilm.mp4\n#EXT-X-ENDLIST\n",
        )
        server.put("/film.mp4", film, tag = tag)
    }

    private suspend fun stopHalfWay(item: MediaItem, film: ByteArray) {
        // The end is held back, or a fast server has sent it before the stop reaches the download.
        server.pace = { _, sent -> if (sent > film.size * 0.9) awaitCancellation() }
        val stopped = KiteDownloads.download(item, store = store).first { it.bytesDone >= film.size / 2 }
        server.pace = { _, _ -> }
        assertFalse(stopped.finished)
        val status = assertNotNull(KiteDownloads.status(item, store))
        assertTrue(status.bytesDone >= stopped.bytesDone && !status.finished, "the status after the stop: $status after $stopped")
        server.asked.value = emptyList()
    }

    @Test
    fun aFileStoppedInTheMiddleGoesOnFromThere() = runBlocking {
        val film = bytes(20 * 1024 * 1024)
        serveOneFile(film, tag = "\"one\"")
        val item = item("/film.m3u8")
        stopHalfWay(item, film)
        assertTrue(download(item).finished)
        val from = server.asked.value.filter { it.path == "/film.mp4" }.map { assertNotNull(it.range).removePrefix("bytes=").removeSuffix("-").toInt() }
        assertTrue(from.single() > film.size * 0.4, "the second run asked again from byte $from of ${film.size}")
        assertSameBytes(film, offline("/film.mp4", item))
    }

    @Test
    fun aFileThatChangedOnTheServerStartsAgain() = runBlocking {
        val item = item("/film.m3u8")
        serveOneFile(bytes(20 * 1024 * 1024), tag = "\"one\"")
        stopHalfWay(item, bytes(20 * 1024 * 1024))
        val newer = bytes(20 * 1024 * 1024, seed = 7)
        serveOneFile(newer, tag = "\"two\"")
        val last = download(item)
        assertTrue(last.finished)
        assertEquals(KiteDownloads.status(item, store), last)
        assertSameBytes(newer, offline("/film.mp4", item))
        // Shorter than what is stored: the server has no such byte.
        KiteDownloads.remove(item, store)
        serveOneFile(newer, tag = "\"two\"")
        stopHalfWay(item, newer)
        val short = bytes(1024 * 1024, seed = 9)
        serveOneFile(short, tag = "\"three\"")
        assertTrue(download(item).finished)
        assertSameBytes(short, offline("/film.mp4", item))
    }

    @Test
    fun aPlainFileIsDownloadedAndGoesOnInTheMiddle() = runBlocking {
        val lesson = bytes(40 * 1024 * 1024)
        server.put("/lesson.mp4", lesson, type = "video/mp4", tag = "\"one\"")
        val item = item("/lesson.mp4")
        stopHalfWay(item, lesson)
        val seen = KiteDownloads.download(item, DownloadSelection(maxVideoHeight = 480), store).toList()
        assertTrue(seen.last().finished)
        assertEquals(lesson.size.toLong(), seen.last().bytesDone)
        assertTrue(seen.first().bytesDone >= lesson.size / 2, "the second run started at ${seen.first()}")
        val asked = server.asked.value.mapNotNull { it.range }
        assertTrue(asked.any { it.removePrefix("bytes=").removeSuffix("-").toInt() >= lesson.size / 2 }, "asked for $asked")
        server.take()
        assertSameBytes(lesson, offline("/lesson.mp4", item))
        assertTrue(download(item).finished)
        assertEquals(emptyList(), server.take())
        KiteDownloads.remove(item, store)
        assertEquals(emptySet(), kept())
    }

    @Test
    fun aFileWithoutSizeOrRangesIsStoredWhole() = runBlocking {
        server.put("/song.mp3", bytes(300_000), ranged = false)
        assertTrue(download(item("/song.mp3")).finished)
        assertSameBytes(bytes(300_000), offline("/song.mp3", item("/song.mp3")))
    }

    @Test
    fun aWebPageIsNotADownload() = runBlocking {
        server.put("/login", "<!DOCTYPE html><html><body>Sign in</body></html>")
        val failure = assertFailsWith<PlaybackException> { download(item("/login")) }
        assertIs<PlaybackError.NotMedia>(failure.error)
        assertEquals(emptyList(), KiteDownloads.items(store))
    }

    @Test
    fun aFullDiskIsNotAServerThatIsGone() = runBlocking {
        server.put("/film.m3u8", playlist("1.ts", "2.ts"))
        for (part in 1..2) server.put("/$part.ts", ByteArray(100_000))
        files.room = 150_000
        val full = assertIs<PlaybackError.StoreFailed>(assertFailsWith<PlaybackException> { download(item("/film.m3u8")) }.error)
        assertEquals("cannot store film.m3u8: No space left on device", full.message)
        files.room = Long.MAX_VALUE
        server.refusal = { HttpStatusCode.Forbidden.takeIf { _ -> it.path.endsWith(".ts") } }
        assertIs<PlaybackError.SourceUnavailable>(assertFailsWith<PlaybackException> { download(item("/film.m3u8")) }.error)
        server.refusal = { null }
        assertTrue(download(item("/film.m3u8")).finished)
    }

    @Test
    fun aDownloadSaysHowMuchItTakesBeforeItsFirstSegment() = runBlocking {
        server.put("/film.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000,AVERAGE-BANDWIDTH=4000\nvideo.m3u8\n")
        server.put("/video.m3u8", playlist("1.ts", "2.ts"))
        for (part in 1..2) server.put("/$part.ts", ByteArray(1_500))
        val first = KiteDownloads.download(item("/film.m3u8"), store = store).first()
        assertEquals(4_000, first.bytesExpected, "8 seconds at 4000 bits per second")
        assertEquals(2, first.resourcesDone, "the playlists alone")
        assertEquals(4_000, KiteDownloads.status(item("/film.m3u8"), store)?.bytesExpected)
        server.put("/song.mp3", ByteArray(5_000))
        assertEquals(5_000, KiteDownloads.download(item("/song.mp3"), store = store).first().bytesExpected)
    }

    @Test
    fun aPlaylistWithVariablesTakesTheSegmentsThatPlaybackWouldAsk() = runBlocking {
        server.put(
            "/film.m3u8",
            "#EXTM3U\n#EXT-X-DEFINE:NAME=\"folder\",VALUE=\"films\"\n#EXT-X-DEFINE:QUERYPARAM=\"token\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=8000\n{\$folder}/video.m3u8?token={\$token}\n",
        )
        server.put(
            "/films/video.m3u8",
            "#EXTM3U\n#EXT-X-DEFINE:IMPORT=\"folder\"\n#EXT-X-DEFINE:NAME=\"part\",VALUE=\"a\"\n#EXT-X-TARGETDURATION:4\n" +
                "#EXT-X-KEY:METHOD=AES-128,URI=\"/{\$folder}/{\$part}.key\"\n#EXT-X-MAP:URI=\"{\$part}.mp4\"\n" +
                "#EXTINF:4,\n/{\$folder}/{\$part}.ts\n#EXT-X-ENDLIST\n",
        )
        val parts = listOf("/films/a.key", "/films/a.mp4", "/films/a.ts")
        for (part in parts) server.put(part, ByteArray(16))
        val film = item("/film.m3u8?token=abc")
        assertTrue(download(film).finished)
        assertEquals((listOf("/film.m3u8", "/films/video.m3u8") + parts).toSet(), server.take().toSet())
        for (part in parts + "/films/video.m3u8?token=abc") offline(part, film)
        assertTrue("{\$folder}" in offline("/film.m3u8?token=abc", film).decodeToString(), "the stored playlist lost its variables")
    }

    /**
     * Serves [mpd] and every file of [files], downloads it and returns what was asked for besides
     * the manifest. The stored manifest then plans the same files again, as offline playback does.
     */
    private suspend fun downloadDash(mpd: String, files: List<String>, selection: DownloadSelection = DownloadSelection()): Set<String> {
        server.put("/film.mpd", mpd)
        for (file in files) server.put(file, ByteArray(100))
        val film = item("/film.mpd")
        assertTrue(download(film, selection).finished)
        val asked = server.take().toSet() - "/film.mpd"
        val stored = assertNotNull(DashDownloads.plan(offline("/film.mpd", film), film.uri, playsCodec = { true }))
        assertEquals(asked, stored.addresses.map { it.removePrefix(server.root) }.toSet(), "the stored manifest names other files")
        for (file in asked) offline(file, film)
        return asked
    }

    private fun mpd(body: String, length: String = "PT8S") =
        "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" mediaPresentationDuration=\"$length\">$body</MPD>"

    private val template =
        "<SegmentTemplate initialization=\"\$RepresentationID\$-init.mp4\" media=\"\$RepresentationID\$-\$Number\$.m4s\" duration=\"4\"/>"

    private fun video(id: String, codecs: String = "avc1.64001f", bandwidth: Int = 1000, more: String = "") =
        "<AdaptationSet mimeType=\"video/mp4\"$more>$template<Representation id=\"$id\" bandwidth=\"$bandwidth\" codecs=\"$codecs\"/></AdaptationSet>"

    @Test
    fun periodsThatStateOnlyTheirStartTakeTheirOwnSegments() = runBlocking {
        val asked = downloadDash(
            mpd("<Period start=\"PT0S\">${video("a")}</Period><Period start=\"PT4S\">${video("b")}</Period>"),
            listOf("/a-init.mp4", "/a-1.m4s", "/b-init.mp4", "/b-1.m4s"),
        )
        assertEquals(setOf("/a-init.mp4", "/a-1.m4s", "/b-init.mp4", "/b-1.m4s"), asked)
    }

    @Test
    fun anInitializationInAFileOfItsOwnIsStored() = runBlocking {
        val asked = downloadDash(
            mpd(
                "<Period><AdaptationSet mimeType=\"video/mp4\"><Representation id=\"v\" bandwidth=\"1000\"><BaseURL>film.mp4</BaseURL>" +
                    "<SegmentBase indexRange=\"0-99\"><Initialization sourceURL=\"init.mp4\"/></SegmentBase></Representation></AdaptationSet></Period>",
            ),
            listOf("/film.mp4", "/init.mp4"),
        )
        assertEquals(setOf("/film.mp4", "/init.mp4"), asked)
    }

    @Test
    fun aManifestWithPrefixesAndSingleQuotesIsCutByItsElements() = runBlocking {
        val body = "<mpd:MPD xmlns:mpd='urn:mpeg:dash:schema:mpd:2011' mediaPresentationDuration='PT4S'><mpd:Period>" +
            "<mpd:AdaptationSet mimeType='video/mp4'><mpd:Representation id='low' bandwidth='10'><mpd:BaseURL>low.mp4?a=1&amp;b=2</mpd:BaseURL>" +
            "</mpd:Representation><mpd:Representation id='a&amp;b' bandwidth='1000'><mpd:BaseURL>high.mp4?a=1&amp;b=2</mpd:BaseURL>" +
            "</mpd:Representation></mpd:AdaptationSet></mpd:Period></mpd:MPD>"
        server.put("/film.mpd", body)
        server.put("/high.mp4", ByteArray(100))
        val film = item("/film.mpd")
        assertTrue(download(film).finished)
        assertEquals(listOf("/film.mpd", "/high.mp4"), server.take())
        val stored = DashManifestParser.parse(offline("/film.mpd", film).decodeToString(), film.uri)
        val kept = stored.periods.single().adaptationSets.single().representations.single()
        assertEquals("a&b" to "${server.root}/high.mp4?a=1&b=2", kept.id to kept.baseUrl)
        assertEquals(100, offline("/high.mp4?a=1&b=2", film).size)
    }

    @Test
    fun theMainSubtitlesComeWithADashDownload() = runBlocking {
        fun text(name: String, role: String, set: String, representation: String) =
            "<AdaptationSet lang=\"en\" $set><Role schemeIdUri=\"urn:mpeg:dash:role:2011\" value=\"$role\"/>" +
                "<Representation id=\"$name\" bandwidth=\"1\" $representation><BaseURL>$name</BaseURL></Representation></AdaptationSet>"
        val picture = listOf("/v-init.mp4", "/v-1.m4s", "/v-2.m4s")
        for ((name, type) in listOf("sub.vtt" to "mimeType=\"text/vtt\"", "sub.ttml" to "mimeType=\"application/ttml+xml\"")) {
            val sets = text("other", "alternate", type, "") + text(name, "main", "", type)
            val asked = downloadDash(mpd("<Period>${video("v")}$sets</Period>"), picture + "/$name")
            assertEquals((picture + "/$name").toSet(), asked)
            KiteDownloads.remove(item("/film.mpd"), store)
        }
    }

    @Test
    fun aDownloadTakesTheNewestCodecThatTheDeviceHasAChipFor() = runBlocking {
        val names = mapOf("avc" to "avc1.640028", "hevc" to "hvc1.1.6.L120.90", "av1" to "av01.0.08M.08")
        val chip = mapOf(
            "hevc" to setOf("avc1", "hvc1"), "av1" to setOf("avc1", "hvc1", "av01"), "avc" to emptySet<String>(),
        )
        server.put(
            "/film.m3u8",
            "#EXTM3U\n" + names.entries.withIndex().joinToString("") { (at, one) ->
                "#EXT-X-STREAM-INF:BANDWIDTH=${8 - at}000000,RESOLUTION=1920x1080,CODECS=\"${one.value},mp4a.40.2\"\n${one.key}.m3u8\n"
            },
        )
        server.put(
            "/film.mpd",
            mpd("<Period>" + names.entries.withIndex().joinToString("", "<AdaptationSet mimeType=\"video/mp4\">", "</AdaptationSet>") { (at, one) ->
                "<Representation id=\"$at\" bandwidth=\"${8 - at}000000\" width=\"1920\" height=\"1080\" codecs=\"${one.value}\"><BaseURL>${one.key}.ts</BaseURL></Representation>"
            } + "</Period>"),
        )
        for (name in names.keys) {
            server.put("/$name.m3u8", playlist("$name.ts"))
            server.put("/$name.ts", ByteArray(10))
        }
        for ((expected, decodes) in chip) for (film in listOf("/film.m3u8", "/film.mpd")) {
            server.take()
            val selection = DownloadSelection(decodesInHardware = { codec, _, _ -> codec.substringBefore('.') in decodes })
            assertTrue(download(item("$film?$expected"), selection).finished)
            assertEquals(listOf("/$expected.ts"), server.take().filter { it.endsWith(".ts") }, "$film with a chip for $decodes")
            KiteDownloads.remove(item("$film?$expected"), store)
        }
    }

    private val noHevc = DownloadSelection(playsCodec = { !it.startsWith("hvc1") && !it.startsWith("hev1") })

    @Test
    fun aRefusedCodecIsNotDownloaded() = runBlocking {
        server.put(
            "/film.m3u8",
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"hvc1.1.6.L120.90,mp4a.40.2\"\nhevc.m3u8\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=5000000,CODECS=\"avc1.640028,mp4a.40.2\"\navc.m3u8\n",
        )
        for (name in listOf("hevc", "avc")) {
            server.put("/$name.m3u8", playlist("$name.ts"))
            server.put("/$name.ts", ByteArray(10))
        }
        assertTrue(download(item("/film.m3u8"), noHevc).finished)
        assertEquals(setOf("/film.m3u8", "/avc.m3u8", "/avc.ts"), server.take().toSet())
        val nothing = assertFailsWith<PlaybackException> { download(item("/film.m3u8?2"), DownloadSelection(playsCodec = { false })) }
        assertIs<PlaybackError.ConfigurationInvalid>(nothing.error)
        // Without the rule the highest one is taken, as the codec is not known to be refused.
        assertTrue(download(item("/film.m3u8?3")).finished)
        assertTrue("/hevc.ts" in server.take())
        val sets = video("h", codecs = "hvc1.1.6.L120.90", bandwidth = 8000) + video("a", bandwidth = 5000)
        assertEquals(
            setOf("/a-init.mp4", "/a-1.m4s", "/a-2.m4s"),
            downloadDash(mpd("<Period>$sets</Period>"), listOf("/a-init.mp4", "/a-1.m4s", "/a-2.m4s"), noHevc),
        )
    }

    @Test
    fun aProtectedStreamIsRefusedBeforeItsFirstSegment() = runBlocking {
        server.put(
            "/film.m3u8",
            playlist("1.ts").replace("#EXTINF", "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://key\",KEYFORMAT=\"com.apple.streamingkeydelivery\"\n#EXTINF"),
        )
        server.put("/master.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000\nfilm.m3u8\n")
        val widevine = "<ContentProtection schemeIdUri=\"urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed\"/>"
        server.put("/film.mpd", mpd("<Period>${video("v").replace("<Segment", "$widevine<Segment")}</Period>"))
        for ((path, system) in listOf("/film.m3u8" to "FairPlay", "/master.m3u8" to "FairPlay", "/film.mpd" to "Widevine")) {
            val refusal = assertFailsWith<PlaybackException> { download(item(path)) }
            assertEquals(system, assertIs<PlaybackError.DrmUnsupported>(refusal.error).system)
        }
        assertEquals(setOf("/film.m3u8", "/master.m3u8", "/film.mpd"), server.take().toSet())
        assertEquals(emptySet(), kept(), "a refused download left files")
    }

    @Test
    fun segmentsAreFetchedAFewAtATime() = runBlocking {
        val names = List(40) { "$it.ts" }
        server.put("/film.m3u8", playlist(*names.toTypedArray()))
        for (name in names) server.put("/$name", ByteArray(1_000))
        val now = MutableStateFlow(0)
        val most = MutableStateFlow(0)
        server.refusal = { request ->
            if (request.path.endsWith(".ts")) {
                val open = now.updateAndGet { it + 1 }
                most.update { maxOf(it, open) }
                delay(100)
                now.update { it - 1 }
            }
            null
        }
        val started = TimeSource.Monotonic.markNow()
        // Cancelled in the middle, and gone on with.
        KiteDownloads.download(item("/film.m3u8"), store = store).first { it.resourcesDone > 15 }
        val seen = KiteDownloads.download(item("/film.m3u8"), store = store).toList()
        val took = started.elapsedNow()
        assertTrue(seen.last().finished)
        assertTrue(seen.first().resourcesDone > 15, "the second run started at ${seen.first()}")
        assertEquals(seen.map { it.resourcesDone }.sorted(), seen.map { it.resourcesDone })
        assertTrue(most.value in 3..8, "${most.value} requests at a time, of two runs of four")
        // One at a time takes four seconds of waits alone.
        assertTrue(took < 3.5.seconds, "40 waits of 100 ms took $took")
        for (name in names) assertEquals(1_000, offline("/$name", item("/film.m3u8")).size)
    }

    @Test
    fun aDownloadGoesThroughABusyServerAndACutConnection() = runBlocking {
        server.put("/film.m3u8", playlist("1.ts", "2.ts"))
        for (part in 1..2) server.put("/$part.ts", bytes(300_000, seed = part), tag = "\"$part\"")
        val busy = MutableStateFlow(1)
        server.refusal = { request ->
            HttpStatusCode.TooManyRequests.takeIf { _ -> request.path == "/1.ts" && busy.getAndUpdate { maxOf(0, it - 1) } > 0 }
        }
        val cuts = MutableStateFlow(1)
        server.pace = { path, sent ->
            if (path == "/2.ts" && sent > 100_000 && cuts.getAndUpdate { maxOf(0, it - 1) } > 0) throw IllegalStateException("cut")
        }
        assertTrue(download(item("/film.m3u8")).finished)
        for (part in 1..2) assertSameBytes(bytes(300_000, seed = part), offline("/$part.ts", item("/film.m3u8")))
        assertEquals(listOf(0, 0), listOf(busy.value, cuts.value))
    }

    /** What was stored before the failure stays, and the next run asks only for the rest. */
    @Test
    fun aDownloadThatFailsInTheMiddleGoesOnLater() = runBlocking {
        val names = List(10) { "$it.ts" }
        server.put("/film.m3u8", playlist(*names.toTypedArray()))
        for (name in names) server.put("/$name", ByteArray(1_000))
        server.refusal = { HttpStatusCode.Forbidden.takeIf { _ -> it.path == "/9.ts" } }
        assertFailsWith<PlaybackException> { download(item("/film.m3u8")) }
        val status = assertNotNull(KiteDownloads.status(item("/film.m3u8"), store))
        assertFalse(status.finished)
        assertFailsWith<PlaybackException> { offline("/9.ts", item("/film.m3u8")) }
        server.refusal = { null }
        server.take()
        assertTrue(download(item("/film.m3u8")).finished)
        val again = server.take()
        assertTrue("/9.ts" in again && again.size <= 5, "asked again for $again")
    }

    /** A master playlist with one picture and the sound in English and in French. */
    private val twoLanguages = "#EXTM3U\n" +
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"en.m3u8\"\n" +
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"French\",LANGUAGE=\"fr\",URI=\"fr.m3u8\"\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"a\"\nvideo.m3u8\n"

    private fun serveTwoLanguages() {
        server.put("/film.m3u8", twoLanguages)
        for (name in listOf("en", "fr", "video")) {
            server.put("/$name.m3u8", playlist("$name-1.ts", "$name-2.ts"))
            for (part in 1..2) server.put("/$name-$part.ts", ByteArray(100 * part) { name[0].code.toByte() })
        }
    }

    @Test
    fun anotherChoiceFetchesWhatItAdds() = runBlocking {
        serveTwoLanguages()
        val film = item("/film.m3u8")
        assertTrue(download(film, DownloadSelection(audioLanguages = listOf("en"))).finished)
        server.take()
        val both = DownloadSelection(audioLanguages = listOf("en", "fr"))
        // Stopped in the middle, the item still plays with the old choice.
        val stopped = KiteDownloads.download(film, both, store).first()
        assertFalse(stopped.finished)
        assertFalse("fr.m3u8" in offline("/film.m3u8", film).decodeToString(), "the new playlist came before its segments")
        assertTrue(download(film, both).finished)
        val asked = server.take()
        assertEquals(setOf("/film.m3u8", "/fr.m3u8", "/fr-1.ts", "/fr-2.ts"), asked.toSet(), "asked for $asked")
        for (name in listOf("en", "fr", "video")) assertEquals(200, offline("/$name-2.ts", film).size)
        assertTrue("fr.m3u8" in offline("/film.m3u8", film).decodeToString() && "en.m3u8" in offline("/film.m3u8", film).decodeToString())
        // French alone drops the English sound.
        val last = download(film, DownloadSelection(audioLanguages = listOf("fr")))
        assertEquals(KiteDownloads.status(film, store), last)
        assertTrue(last.finished)
        assertEquals(listOf("/film.m3u8"), server.take())
        assertFailsWith<PlaybackException> { offline("/en-1.ts", film) }
        assertEquals(200, offline("/fr-2.ts", film).size)
        KiteDownloads.remove(film, store)
        assertEquals(emptySet(), kept())
    }

    @Test
    fun anEpisodeStillPlaysAfterTheOneBeforeItWasRemoved() = runBlocking {
        for (episode in 1..2) {
            server.put("/$episode.m3u8", playlist("intro.ts", "$episode.ts"))
            server.put("/$episode.ts", ByteArray(10 * episode))
        }
        server.put("/intro.ts", ByteArray(5))
        assertTrue(download(item("/1.m3u8")).finished)
        assertTrue(download(item("/2.m3u8")).finished)
        assertEquals(1, server.take().count { it == "/intro.ts" }, "the shared segment was fetched twice")
        KiteDownloads.remove(item("/1.m3u8"), store)
        assertEquals(listOf(item("/2.m3u8").uri), KiteDownloads.items(store))
        assertEquals(true, KiteDownloads.status(item("/2.m3u8"), store)?.finished)
        assertEquals(null, KiteDownloads.status(item("/1.m3u8"), store))
        assertEquals(5, offline("/intro.ts", item("/2.m3u8")).size)
        assertEquals(20, offline("/2.ts", item("/2.m3u8")).size)
    }

    /** Two that run together ask for a shared segment once, or the later answer takes the stored one away. */
    @Test
    fun twoEpisodesAtOnceFetchTheirSharedSegmentOnce() = runBlocking {
        for (episode in 1..2) {
            server.put("/$episode.m3u8", playlist("intro.ts", "$episode.ts"))
            server.put("/$episode.ts", ByteArray(10 * episode))
        }
        server.put("/intro.ts", ByteArray(5))
        server.refusal = { request -> null.also { if (request.path == "/intro.ts") delay(500) } }
        val manager = KiteDownloadManager(store, DownloadRules(keepFreeBytes = 0), { DownloadConditions(online = true) })
        for (episode in 1..2) manager.add(DownloadRequest("$episode", server.root + "/$episode.m3u8"))
        manager.runUntilDone()
        assertEquals(1, server.take().count { it == "/intro.ts" }, "the shared segment was fetched twice")
        for (episode in 1..2) assertEquals(5, offline("/intro.ts", item("/$episode.m3u8")).size)
    }

    /** The second looks for the shared segment while the first stores it, and is paused then. */
    @Test
    fun oneThatIsPausedLeavesTheSharedSegmentOfTheOther() = runBlocking {
        for (sent in listOf(100_000, 4_500_000)) {
            for (episode in 1..2) {
                server.put("/$episode.m3u8", playlist("intro.ts", "$episode.ts"))
                server.put("/$episode.ts", ByteArray(10))
            }
            server.put("/intro.ts", ByteArray(6_000_000) { 0x47 })
            val goOn = CompletableDeferred<Unit>()
            val stands = CompletableDeferred<Unit>()
            server.pace = { path, at -> if (path == "/intro.ts" && at > sent) { stands.complete(Unit); goOn.await() } }
            val manager = KiteDownloadManager(store, DownloadRules(keepFreeBytes = 0), { DownloadConditions(online = true) })
            val run = launch(Dispatchers.Default) { manager.run() }
            suspend fun entry(id: String, what: (DownloadEntry) -> Boolean) = withTimeout(20.seconds) {
                manager.downloads.first { all -> all.any { it.request.id == id && what(it) } }.first { it.request.id == id }
            }
            manager.add(DownloadRequest("1", server.root + "/1.m3u8"))
            stands.await()
            manager.add(DownloadRequest("2", server.root + "/2.m3u8"))
            val _ = entry("2") { it.progress != null }
            if (sent < 1_000_000) assertTrue(manager.pause("2"))
            goOn.complete(Unit)
            val _ = entry("1") { it.status == DownloadStatus.Finished }
            assertEquals(6_000_000, offline("/intro.ts", item("/1.m3u8")).size, "held after $sent")
            if (sent >= 1_000_000) {
                val both = listOf("1", "2").map { id -> entry(id) { it.status == DownloadStatus.Finished }.progress?.bytesDone }
                assertEquals(both[0], both[1], "a part that was there counted twice")
            }
            manager.removeAll()
            run.cancelAndJoin()
        }
    }

    private val page = "\n<!DOCTYPE html>\n<html><body>Sign in to the hotel network</body></html>"

    private fun serveSegments(count: Int, missing: Set<Int> = emptySet()): MediaItem {
        server.put("/film.m3u8", playlist(*Array(count) { "s$it.ts" }))
        for (at in 0 until count) if (at !in missing) server.put("/s$at.ts", ByteArray(100) { 0x47 })
        return item("/film.m3u8")
    }

    /** #1872: a login page with status 200 counted as a segment, and the film ended there offline. */
    @Test
    fun aLoginPageInPlaceOfASegmentFailsTheDownload() = runBlocking {
        val film = serveSegments(6)
        server.put("/s3.ts", page)
        val failure = assertIs<PlaybackError.SourceUnavailable>(assertFailsWith<PlaybackException> { download(film) }.error)
        assertTrue("web page" in failure.message, failure.message)
        assertFalse(assertNotNull(KiteDownloads.status(film, store)).finished)
        assertFailsWith<PlaybackException> { offline("/s3.ts", film) }
        server.put("/s3.ts", ByteArray(100) { 0x47 })
        assertTrue(download(film).finished)
        assertEquals(0x47, offline("/s3.ts", film)[0])
    }

    @Test
    fun aLoginPageInPlaceOfAPlaylistOrAKeyFailsTheDownload() = runBlocking<Unit> {
        serveTwoLanguages()
        server.put("/en.m3u8", page)
        val child = assertFailsWith<PlaybackException> { download(item("/film.m3u8")) }
        assertTrue("web page" in assertIs<PlaybackError.SourceUnavailable>(child.error).message)
        server.put("/locked.m3u8", playlist("s.ts").replace("#EXTINF", "#EXT-X-KEY:METHOD=AES-128,URI=\"film.key\"\n#EXTINF"))
        server.put("/s.ts", ByteArray(100) { 0x47 })
        server.put("/film.key", page)
        val key = assertFailsWith<PlaybackException> { download(item("/locked.m3u8")) }
        assertIs<PlaybackError.SourceUnavailable>(key.error)
    }

    /** #1872: a download of an older version that holds a page is repaired by the next call. */
    @Test
    fun aStoredLoginPageIsAskedForAgain() = runBlocking {
        val film = serveSegments(4)
        assertTrue(download(film).finished)
        val bytes = page.encodeToByteArray()
        val name = Downloads(store, offline = false, film.uri).name(server.root + "/s2.ts")
        store.remove(name)
        store.open(name).use { entry ->
            entry.write(0).use { it.write(bytes, 0, bytes.size); it.publish() }
            entry.putRecord(
                StoredResponse(
                    location = server.root + "/s2.ts", size = bytes.size.toLong(), ranged = true, contentType = "text/html", entityTag = null,
                    lastModified = null, date = null, responseSeconds = 0, initialAgeSeconds = 0, statedLifetimeSeconds = null, noCache = false,
                ).encode(),
            )
        }
        server.take()
        assertTrue(download(film).finished)
        assertEquals(listOf("/s2.ts"), server.take())
        assertEquals(100, offline("/s2.ts", film).size)
    }

    /** #1873: one segment that the server does not have ended every download of the film. */
    @Test
    fun aMissingSegmentLeavesAGap() = runBlocking {
        val film = serveSegments(10, missing = setOf(5))
        val last = download(film)
        assertTrue(last.finished)
        assertEquals(10 to 1, last.resourcesDone to last.resourcesMissing)
        assertEquals(last, KiteDownloads.status(film, store))
        for (at in (0..9) - 5) assertEquals(100, offline("/s$at.ts", film).size)
        // Offline it fails as a segment that is gone does online, which the player skips.
        assertIs<ResourceGone>(assertFailsWith<KtorMediaIoException> { offline("/s5.ts", film) }.cause)
        server.take()
        server.put("/s5.ts", ByteArray(100))
        val whole = download(film)
        assertEquals(listOf("/s5.ts"), server.take(), "the next call asks once more for what was missing and for nothing else")
        assertEquals(11 to 0, whole.resourcesDone to whole.resourcesMissing)
        KiteDownloads.remove(film, store)
        assertEquals(emptySet(), kept())
    }

    @Test
    fun manyMissingSegmentsOrAMissingKeyFailTheDownload() = runBlocking {
        assertFailsWith<PlaybackException> { download(serveSegments(10, missing = setOf(2, 6))) }
        KiteDownloads.remove(item("/film.m3u8"), store)
        server.put("/locked.m3u8", playlist("s0.ts", "s1.ts", "s3.ts").replaceFirst("#EXTINF", "#EXT-X-KEY:METHOD=AES-128,URI=\"gone.key\"\n#EXTINF"))
        assertFailsWith<PlaybackException> { download(item("/locked.m3u8")) }
        // The last three of a long film: playback ends with an error there as well.
        server.put("/long.m3u8", playlist(*Array(80) { "l$it.ts" }))
        for (at in 0 until 77) server.put("/l$at.ts", ByteArray(10))
        assertFailsWith<PlaybackException> { download(item("/long.m3u8")) }
        Unit
    }

    /** #1874: a live stream and a list of songs read as a wrong setting of the player. */
    @Test
    fun aRefusedAddressSaysWhatItHolds() = runBlocking {
        server.put("/news.m3u8", playlist("a.ts").replace("#EXT-X-ENDLIST\n", ""))
        server.put("/songs.m3u", "#EXTM3U\n#EXTINF:200,One\none.mp3\n#EXTINF:180,Two\ntwo.mp3\n")
        server.put("/songs.pls", "[playlist]\nFile1=one.mp3\n")
        server.put("/songs.xspf", "<?xml version=\"1.0\"?><playlist version=\"1\" xmlns=\"http://xspf.org/ns/0/\"/>")
        server.put("/film.ism/Manifest", "<SmoothStreamingMedia MajorVersion=\"2\" MinorVersion=\"0\" Duration=\"0\"/>")
        server.put("/live.mpd", "<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" type=\"dynamic\" availabilityStartTime=\"2024-01-01T00:00:00Z\"><Period>${video("a")}</Period></MPD>")
        val reasons = listOf("/news.m3u8", "/songs.m3u", "/songs.pls", "/songs.xspf", "/film.ism/Manifest", "/live.mpd").map { path ->
            assertIs<PlaybackError.DownloadRefused>(assertFailsWith<PlaybackException>(path) { download(item(path)) }.error, path).reason
        }
        val list = DownloadRefusal.ListOfItems
        assertEquals(listOf(DownloadRefusal.LiveStream, list, list, list, DownloadRefusal.SmoothStreaming, DownloadRefusal.LiveStream), reasons)
        assertEquals(emptyList(), KiteDownloads.items(store))
    }

    /** #1883: a film asked for in French came in English when the stream spelled its languages with three letters. */
    @Test
    fun languagesMatchHoweverTheStreamSpellsThem() = runBlocking {
        fun sound(id: String, lang: String) =
            "<AdaptationSet mimeType=\"audio/mp4\" lang=\"$lang\">$template<Representation id=\"$id\" bandwidth=\"100\" codecs=\"mp4a.40.2\"/></AdaptationSet>"
        val sets = video("v") + sound("en", "eng") + sound("fr", "fre")
        fun files(vararg ids: String) = ids.flatMap { listOf("/$it-init.mp4", "/$it-1.m4s", "/$it-2.m4s") }
        val asked = downloadDash(mpd("<Period>$sets</Period>"), files("v", "en", "fr"), DownloadSelection(audioLanguages = listOf("fr")))
        assertEquals(files("v", "fr").toSet(), asked)
        val status = assertNotNull(KiteDownloads.status(item("/film.mpd"), store))
        assertEquals(listOf("fre") to emptyList(), status.audioLanguages to status.missingAudioLanguages)

        serveTwoLanguages()
        val spanish = DownloadSelection(audioLanguages = listOf("es", "fr-CA"), subtitleLanguages = listOf("de"))
        val first = KiteDownloads.download(item("/film.m3u8"), spanish, store).first()
        assertEquals(listOf("fr"), first.audioLanguages)
        assertEquals(listOf("es") to listOf("de"), first.missingAudioLanguages to first.missingSubtitleLanguages)
    }

    /** #1883: online the player shows the translation of signs by itself, so offline has to have it. */
    @Test
    fun theForcedSubtitlesOfTheSoundComeAlong() = runBlocking {
        serveTwoLanguages()
        fun text(name: String, language: String) =
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"$name\",LANGUAGE=\"$language\",FORCED=YES,URI=\"$name.m3u8\"\n"
        server.put("/signs.m3u8", twoLanguages.replace("#EXT-X-STREAM-INF:", text("t-en", "eng") + text("t-fr", "fra") + "#EXT-X-STREAM-INF:SUBTITLES=\"s\","))
        for (name in listOf("t-en", "t-fr")) {
            server.put("/$name.m3u8", playlist("$name.vtt"))
            server.put("/$name.vtt", "WEBVTT\n")
        }
        val last = download(item("/signs.m3u8"), DownloadSelection(audioLanguages = listOf("fr")))
        assertTrue(last.finished)
        assertEquals(listOf("fra"), last.subtitleLanguages)
        val asked = server.take()
        assertTrue("/t-fr.vtt" in asked && "/t-en.vtt" !in asked, "asked for $asked")
    }

    private val soundOnly = DownloadSelection(picture = DownloadPicture.OnlyIfNeeded)

    /** #1886: the sound of a stream comes alone, and a later download adds only the picture. */
    @Test
    fun anHlsDownloadCanTakeTheSoundAlone() = runBlocking {
        fun sound(name: String, language: String, more: String) =
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"$name\",LANGUAGE=\"$language\"$more,URI=\"$name.m3u8\"\n"
        server.put(
            "/talk.m3u8",
            "#EXTM3U\n" + sound("en", "en", ",DEFAULT=YES") + sound("fr", "fr", "") +
                "#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"avc1.640028,mp4a.40.2\",RESOLUTION=1920x1080,AUDIO=\"a\"\nhigh.m3u8\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=900000,CODECS=\"avc1.640028,mp4a.40.2\",RESOLUTION=640x360,AUDIO=\"a\"\nlow.m3u8\n",
        )
        for (name in listOf("en", "fr", "high", "low")) {
            server.put("/$name.m3u8", playlist("$name-1.aac", "$name-2.aac"))
            for (part in 1..2) server.put("/$name-$part.aac", ByteArray(100))
        }
        val talk = item("/talk.m3u8")
        val first = KiteDownloads.download(talk, soundOnly, store).first()
        assertTrue(first.pictureLeftOut)
        assertEquals(listOf("en"), first.audioLanguages)
        assertEquals(200, first.bytesExpected)
        server.take()
        val stopped = assertNotNull(KiteDownloads.status(talk, store))
        assertEquals(true to 200L, stopped.pictureLeftOut to stopped.bytesExpected)
        val last = download(talk, soundOnly)
        assertTrue(last.finished && last.pictureLeftOut, "$last")
        assertTrue(server.take().none { "high" in it || "low" in it }, "the picture came too")
        val master = offline("/talk.m3u8", talk).decodeToString()
        assertTrue("avc1" !in master && "high" !in master && "\nen.m3u8" in master && "URI" !in master, master)
        assertTrue("BANDWIDTH=200," in master, master)
        offline("/en-2.aac", talk)

        val whole = download(talk)
        assertTrue(whole.finished && !whole.pictureLeftOut)
        val added = server.take()
        assertTrue("/high-1.aac" in added && "/en-1.aac" !in added && "/en-2.aac" !in added, "asked for $added")
    }

    @Test
    fun aSoundDownloadTakesTheVariantWithoutAPictureOrTheSmallestOne() = runBlocking {
        val films = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS=\"avc1.640028,mp4a.40.2\"\nhigh.m3u8\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=900000,CODECS=\"avc1.640028,mp4a.40.2\"\nlow.m3u8\n"
        server.put("/muxed.m3u8", films)
        server.put("/alone.m3u8", films + "#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.2\"\nsound.m3u8\n")
        for (name in listOf("high", "low", "sound")) {
            server.put("/$name.m3u8", playlist("$name.ts"))
            server.put("/$name.ts", ByteArray(100))
        }
        for (picture in listOf(DownloadPicture.OnlyIfNeeded, DownloadPicture.Never)) {
            val alone = item("/alone.m3u8?$picture")
            val last = download(alone, DownloadSelection(picture = picture))
            assertTrue(last.finished && last.pictureLeftOut, "$last")
            assertEquals(setOf("/alone.m3u8", "/sound.m3u8", "/sound.ts"), server.take().toSet())
            assertTrue(download(alone, DownloadSelection(picture = picture)).pictureLeftOut, "forgotten by a second run")
            server.take()
            KiteDownloads.remove(alone, store)
        }
        val needed = download(item("/muxed.m3u8"), soundOnly)
        assertTrue(needed.finished && !needed.pictureLeftOut, "$needed")
        assertEquals(setOf("/muxed.m3u8", "/low.m3u8", "/low.ts"), server.take().toSet())
        server.put("/film.mp4", ByteArray(1000))
        server.put("/song.mp3", "ID3".encodeToByteArray() + ByteArray(1000))
        val several = MediaItem.ofParts(listOf(MediaPart(item("/film.mp4").uri), MediaPart(item("/song.mp3").uri)))
        val refused = assertFailsWith<PlaybackException> { download(several) }
        assertEquals(DownloadRefusal.SeveralFiles, assertIs<PlaybackError.DownloadRefused>(refused.error).reason)
        val never = DownloadSelection(picture = DownloadPicture.Never)
        for (path in listOf("/muxed.m3u8?2", "/low.m3u8", "/film.mp4")) {
            val refusal = assertFailsWith<PlaybackException>(path) { download(item(path), never) }
            assertEquals(DownloadRefusal.PictureInside, assertIs<PlaybackError.DownloadRefused>(refusal.error).reason)
        }
        assertTrue(download(item("/song.mp3"), never).finished)
        assertTrue(download(item("/film.mp4"), soundOnly).finished)
    }

    @Test
    fun aDashDownloadCanTakeTheSoundAlone() = runBlocking {
        fun sound(id: String) =
            "<AdaptationSet mimeType=\"audio/mp4\" lang=\"$id\">$template<Representation id=\"$id\" bandwidth=\"800\" codecs=\"mp4a.40.2\"/></AdaptationSet>"
        fun files(vararg ids: String) = ids.flatMap { listOf("/$it-init.mp4", "/$it-1.m4s", "/$it-2.m4s") }
        val film = mpd("<Period>${video("v", bandwidth = 8000)}${video("w", bandwidth = 80)}${sound("en")}</Period>")
        val talk = item("/film.mpd")
        server.put("/film.mpd", film)
        for (file in files("v", "w", "en")) server.put(file, ByteArray(100))
        val first = KiteDownloads.download(talk, soundOnly, store).first()
        assertEquals(true to 800L, first.pictureLeftOut to first.bytesExpected)
        KiteDownloads.remove(talk, store)
        server.take()
        assertEquals(files("en").toSet(), downloadDash(film, files("v", "w", "en"), soundOnly))
        assertTrue(download(talk, soundOnly).pictureLeftOut, "forgotten by a second run")
        assertTrue(download(talk).finished)
        assertEquals((files("v") + "/film.mpd").toSet(), server.take().toSet(), "the picture is all that was missing")
        KiteDownloads.remove(talk, store)
        // A part with no sound of its own keeps the picture of the whole film.
        val mixed = mpd("<Period>${video("v", bandwidth = 8000)}${video("w", bandwidth = 80)}</Period>")
        assertEquals(files("w").toSet(), downloadDash(mixed, files("v", "w"), soundOnly))
        val refusal = assertFailsWith<PlaybackException> { download(item("/film.mpd?2"), DownloadSelection(picture = DownloadPicture.Never)) }
        assertEquals(DownloadRefusal.PictureInside, assertIs<PlaybackError.DownloadRefused>(refusal.error).reason)
    }

    /** #1527: the smallest pictures of an HLS stream, or the size that was asked for, and only one size. */
    @Test
    fun theSeekBarPicturesOfAnHlsStreamComeAlong() = runBlocking {
        fun images(name: String, height: Int, bandwidth: Int) =
            "#EXT-X-IMAGE-STREAM-INF:BANDWIDTH=$bandwidth,RESOLUTION=${height * 2}x$height,CODECS=\"jpeg\",URI=\"$name.m3u8\"\n"
        server.put("/film.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=8000\nv.m3u8\n" + images("big", 180, 4000) + images("mid", 90, 2000) + images("small", 45, 1000))
        server.put("/v.m3u8", playlist("v-1.ts", "v-2.ts"))
        for (part in 1..2) server.put("/v-$part.ts", ByteArray(100))
        for (name in listOf("big", "mid", "small")) {
            server.put("/$name.m3u8", playlist("$name-1.jpg", "$name-2.jpg"))
            // The server lost one picture, and the film is worth having without it.
            server.put("/$name-1.jpg", ByteArray(100))
        }
        val film = item("/film.m3u8")
        val without = DownloadSelection(thumbnails = false)
        val video = setOf("/film.m3u8", "/v.m3u8", "/v-1.ts", "/v-2.ts")
        assertEquals(8000L, KiteDownloads.download(film, without, store).first().bytesExpected)
        assertTrue(download(film, without).finished)
        assertEquals(video, server.take().toSet())
        for ((height, name) in listOf(null to "small", 100 to "mid", 1080 to "big")) {
            val first = KiteDownloads.download(film, DownloadSelection(maxThumbnailHeight = height), store).first()
            assertEquals(8000L + mapOf("small" to 1000, "mid" to 2000, "big" to 4000).getValue(name), first.bytesExpected)
            val last = download(film, DownloadSelection(maxThumbnailHeight = height))
            assertTrue(last.finished, "$last")
            assertEquals(1, last.resourcesMissing)
            assertTrue(server.take().filter { ".jpg" in it }.all { name in it }, "pictures of another size than $name")
            assertEquals(100, offline("/$name-1.jpg", film).size)
        }
        val gone = runCatching { offline("/small-1.jpg", film) }
        assertTrue(gone.isFailure, "another size stayed")
    }

    @Test
    fun theSeekBarPicturesOfADashStreamAndOfTheItemComeAlong() = runBlocking {
        fun images(id: String, height: Int) = "<Representation id=\"$id\" bandwidth=\"100\" width=\"${height * 2}\" height=\"$height\">" +
            "<EssentialProperty schemeIdUri=\"http://dashif.org/thumbnail_tile\" value=\"1x1\"/></Representation>"
        val set = "<AdaptationSet mimeType=\"image/jpeg\"><SegmentTemplate media=\"\$RepresentationID\$-\$Number\$.jpg\" duration=\"4\"/>" +
            images("big", 180) + images("small", 45) + "</AdaptationSet>"
        val picture = listOf("/v-init.mp4", "/v-1.m4s", "/v-2.m4s")
        val small = listOf("/small-1.jpg", "/small-2.jpg")
        server.put("/film.mpd", mpd("<Period>${video("v")}$set</Period>"))
        for (file in picture + small.first()) server.put(file, ByteArray(100))
        server.put("/own.vtt", "WEBVTT\n\n00:00.000 --> 00:04.000\nown/a.jpg#xywh=0,0,16,9\n\n00:04.000 --> 00:08.000\nown/a.jpg#xywh=16,0,16,9\n")
        server.put("/own/a.jpg", ByteArray(50))
        val film = MediaItem(server.root + "/film.mpd", thumbnails = ThumbnailSource(server.root + "/own.vtt"))
        val last = download(film)
        assertTrue(last.finished, "$last")
        assertEquals(1, last.resourcesMissing)
        assertEquals((picture + small + "/film.mpd" + "/own.vtt" + "/own/a.jpg").toSet(), server.take().toSet())
        assertEquals(50, offline("/own/a.jpg", film).size)
        assertEquals(film.thumbnails, KiteDownloads.downloaded(store).single().item.thumbnails)
    }

    /** #1725: what the app said of the item comes back from a new store, and no login with it. */
    @Test
    fun aDownloadKeepsTheDetailsAndTheFilesOfItsItem() = runBlocking {
        val cover = bytes(3000)
        for (path in listOf("/film.mp4", "/sound.m4a", "/cover.jpg", "/en.srt", "/chapters.json")) server.put(path, if (path == "/cover.jpg") cover else ByteArray(500) { 7 })
        server.put("/film.m3u8", playlist("film.mp4"))
        val login = server.root.replace("://", "://ana:s3cret@")
        for (path in listOf("/film.mp4?own", "/film.m3u8")) {
            @OptIn(KitePlayerLowLevelApi::class)
            val item = MediaItem(
                login + path,
                headers = mapOf("Authorization" to "Bearer s3cret"),
                openOptions = mapOf("cookies" to "s3cret"),
                title = "The\tLight\nhouse \\",
                artist = "Ana",
                album = "Shorts",
                cover = CoverSource("$login/cover.jpg"),
                chaptersUri = "$login/chapters.json",
                externalSubtitles = listOf(SubtitleSource(server.root + "/en.srt", language = "en"), SubtitleSource(server.root + "/lost.srt")),
                externalAudio = listOf(AudioSource(server.root + "/sound.m4a", language = "fr")),
                extras = mapOf("shelf" to "7", "a header.b" to "x"),
            )
            val first = KiteDownloads.download(item, store = store).first()
            // The film and the sound. The small files are not asked about.
            if ("m3u8" !in path) assertEquals(1000, first.bytesExpected)
            val last = download(item)
            assertTrue(last.finished, "$last")
            assertEquals(1, last.resourcesMissing, "$last")
            server.take()
            val again = openStore()
            val found = KiteDownloads.downloaded(again).single()
            assertEquals(last, found.progress)
            assertEquals(4.seconds.takeIf { "m3u8" in path }, found.duration)
            assertEquals(server.root + path, found.item.uri)
            assertEquals(listOf(item.title, "Ana", "Shorts"), listOf(found.item.title, found.item.artist, found.item.album))
            assertEquals(item.extras, found.item.extras)
            assertEquals(server.root + "/cover.jpg", found.item.cover?.uri)
            assertEquals(item.externalSubtitles, found.item.externalSubtitles)
            assertEquals(item.externalAudio, found.item.externalAudio)
            assertEquals(emptyMap(), found.item.headers)
            for ((name, entry) in files.files) assertFalse("s3cret" in entry.decodeToString(), "a login is in $name")
            assertSameBytes(cover, offline("/cover.jpg", found.item))
            assertEquals(500, offline("/sound.m4a", found.item).size)
            assertEquals(500, offline("/chapters.json", found.item).size)
            // Going on with the address alone takes nothing away, and asks only for the file that was missing.
            assertTrue(download(MediaItem(server.root + path)).finished)
            assertEquals(listOf("/lost.srt"), server.take())
            assertEquals(item.title, KiteDownloads.downloaded(again).single().item.title)
            // Without the files, and then without anything.
            assertTrue(download(item, DownloadSelection(itemFiles = false)).finished)
            assertFailsWith<PlaybackException> { offline("/cover.jpg", found.item) }
            again.close()
            KiteDownloads.remove(MediaItem(server.root + path), store)
            server.take()
            assertEquals(emptySet(), kept(), "files stayed after the removal")
        }
    }

    /** Ten real downloads through [KiteDownloadManager], one of which the server does not have (#1526). */
    @Test
    fun aManagerDownloadsTenFilesAndPlaysThemOffline() = runBlocking {
        for (each in 0..9) if (each != 4) server.put("/film-$each.mp4", film(each))
        val manager = KiteDownloadManager(store, DownloadRules(maxAtOnce = 3, keepFreeBytes = 0), { DownloadConditions(online = true) })
        for (each in 0..9) manager.add(DownloadRequest("$each", server.root + "/film-$each.mp4"))
        manager.runUntilDone()
        for (entry in manager.downloads.value) {
            if (entry.request.id == "4") {
                assertIs<DownloadStatus.Failed>(entry.status)
            } else {
                assertEquals(DownloadStatus.Finished, entry.status, entry.request.id)
                val path = "/film-${entry.request.id}.mp4"
                assertSameBytes(film(entry.request.id.toInt()), offline(path, item(path)))
            }
        }
        manager.removeAll()
        assertEquals(emptyList(), KiteDownloads.items(store))
    }

    private fun film(seed: Int) = bytes(50_000, seed)

    /** A server that gives each address a signature and refuses an old one (#1761). */
    @Test
    fun aDownloadGoesOnAndPlaysWithAnotherSignature() = runBlocking {
        val signed = assertNotNull(
            directorySegmentStore(files, "/signed", Long.MAX_VALUE, addressRule = StoredAddressRule.withoutQueryParts("sig", "end")),
        )
        var valid = ""
        fun sign(signature: String) {
            valid = signature
            val end = "?sig=$signature&end=9"
            server.put("/film.m3u8", "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nv.m3u8$end\n")
            server.put(
                "/v.m3u8",
                "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-KEY:METHOD=AES-128,URI=\"k.bin$end\"\n" +
                    (1..4).joinToString("") { "#EXTINF:4,\nseg.ts?n=$it&sig=$signature&end=9\n" } + "#EXT-X-ENDLIST\n",
            )
        }
        server.put("/k.bin", ByteArray(16))
        server.put("/seg.ts", ByteArray(100))
        var ends = 2
        val asked = kotlinx.atomicfu.atomic(0)
        server.refusal = { request ->
            if (request.path == "/seg.ts" && "sig=two" in request.query) asked.incrementAndGet()
            when {
                "sig=$valid" !in request.query -> HttpStatusCode.Forbidden
                request.path == "/seg.ts" && ends-- <= 0 -> HttpStatusCode.Forbidden
                else -> null
            }
        }
        fun film() = item("/film.m3u8?sig=$valid&end=9")
        sign("one")
        assertFailsWith<PlaybackException> { KiteDownloads.download(film(), store = signed).last() }
        sign("two")
        ends = 100
        assertFalse(assertNotNull(KiteDownloads.status(film(), signed), "the download is not known with the new address").finished)
        // Segments load a few at a time, and the refused one can stop another before it is stored.
        val kept = Downloads(signed, offline = false, film().uri).let { stored -> (1..4).count { stored.holds("${server.root}/seg.ts?n=$it&sig=$valid&end=9") } }
        server.take()
        assertTrue(KiteDownloads.download(film(), store = signed).last().finished)
        server.take()
        // Counted by the signature, because a request of the first run can still arrive.
        assertEquals(4 - kept, asked.value, "stored segments were asked for again")
        assertEquals(1, KiteDownloads.items(signed).size)
        sign("three")
        assertTrue(KiteDownloads.download(film(), store = signed).last().finished)
        assertEquals(emptyList(), server.take(), "a finished download asked again")
        val downloads = Downloads(signed, offline = true, film().uri)
        KtorMediaIo.open(film().uri, null, emptyMap(), HttpReaderPolicy(), redirects = null, downloads = downloads).use { root ->
            for (path in listOf("/v.m3u8?sig=four&end=9", "/k.bin?end=1&sig=four", "/seg.ts?n=1&sig=four", "/seg.ts?n=4&sig=four")) {
                assertNotNull(root.openRelated(server.root + path, null), path).close()
            }
            assertFailsWith<PlaybackException> { root.openRelated(server.root + "/seg.ts?n=5&sig=four", null) }
        }
        assertEquals(emptyList(), server.take(), "the offline player sent a request")
        val manager = KiteDownloadManager(signed, DownloadRules(keepFreeBytes = 0), { DownloadConditions(online = true) })
        manager.add(DownloadRequest("film", server.root + "/film.m3u8?sig=four"))
        manager.add(DownloadRequest("film", server.root + "/film.m3u8?sig=five"))
        assertFailsWith<IllegalArgumentException> { manager.add(DownloadRequest("other", server.root + "/film.m3u8?sig=six")) }
        KiteDownloads.remove(film(), signed)
        assertEquals(emptyList(), KiteDownloads.items(signed))
        signed.close()
    }
}
