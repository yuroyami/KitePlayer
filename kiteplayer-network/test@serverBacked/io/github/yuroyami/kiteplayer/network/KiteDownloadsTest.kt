@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.network.dash.DashDownloads
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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
        val stopped = KiteDownloads.download(item, store = store).first { it.bytesDone >= film.size / 2 }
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
        assertContentEquals(film, offline("/film.mp4", item))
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
        assertContentEquals(newer, offline("/film.mp4", item))
        // Shorter than what is stored: the server has no such byte.
        KiteDownloads.remove(item, store)
        serveOneFile(newer, tag = "\"two\"")
        stopHalfWay(item, newer)
        val short = bytes(1024 * 1024, seed = 9)
        serveOneFile(short, tag = "\"three\"")
        assertTrue(download(item).finished)
        assertContentEquals(short, offline("/film.mp4", item))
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
        assertContentEquals(lesson, offline("/lesson.mp4", item))
        assertTrue(download(item).finished)
        assertEquals(emptyList(), server.take())
        KiteDownloads.remove(item, store)
        assertEquals(emptySet(), kept())
    }

    @Test
    fun aFileWithoutSizeOrRangesIsStoredWhole() = runBlocking {
        server.put("/song.mp3", bytes(300_000), ranged = false)
        assertTrue(download(item("/song.mp3")).finished)
        assertContentEquals(bytes(300_000), offline("/song.mp3", item("/song.mp3")))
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
        server.refusal = { HttpStatusCode.NotFound.takeIf { _ -> it.path.endsWith(".ts") } }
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
        assertTrue(took < 2.seconds, "40 waits of 100 ms took $took")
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
        for (part in 1..2) assertContentEquals(bytes(300_000, seed = part), offline("/$part.ts", item("/film.m3u8")))
        assertEquals(listOf(0, 0), listOf(busy.value, cuts.value))
    }

    /** What was stored before the failure stays, and the next run asks only for the rest. */
    @Test
    fun aDownloadThatFailsInTheMiddleGoesOnLater() = runBlocking {
        val names = List(10) { "$it.ts" }
        server.put("/film.m3u8", playlist(*names.toTypedArray()))
        for (name in names) server.put("/$name", ByteArray(1_000))
        server.refusal = { HttpStatusCode.NotFound.takeIf { _ -> it.path == "/9.ts" } }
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
    private fun serveTwoLanguages() {
        server.put(
            "/film.m3u8",
            "#EXTM3U\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"English\",LANGUAGE=\"en\",DEFAULT=YES,URI=\"en.m3u8\"\n" +
                "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"French\",LANGUAGE=\"fr\",URI=\"fr.m3u8\"\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=\"a\"\nvideo.m3u8\n",
        )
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
}
