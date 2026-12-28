package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.network.DownloadPicture
import io.github.yuroyami.kiteplayer.network.DownloadProgress
import io.github.yuroyami.kiteplayer.network.DownloadSelection
import io.github.yuroyami.kiteplayer.network.KiteDownloads
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.github.yuroyami.kiteplayer.network.fileDownloadStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Offline downloads (#680) through the whole player: one rendition of an HLS and of a DASH
 * presentation is downloaded from a local server into a download store, stopped half way, resumed
 * by a new store over the same directory, and then played offline to its end, with a seek, while
 * the server counts every request it is asked. It is asked none.
 */
class OfflineDownloadPlaybackTest {

    /** Serves the files of [media] with ranges, and records every path it is asked for. */
    private class Server(private val media: File) : AutoCloseable {
        val asked = CopyOnWriteArrayList<String>()
        private val executor = Executors.newCachedThreadPool { task -> Thread(task, "offline-http").apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.use {
                    val path = exchange.requestURI.path.removePrefix("/")
                    val range = exchange.requestHeaders.getFirst("Range")
                    asked += path
                    val file = File(media, path)
                    if (!file.isFile || file.parentFile != media) {
                        exchange.sendResponseHeaders(404, -1)
                        return@createContext
                    }
                    val body = file.readBytes()
                    when {
                        path.endsWith(".m3u8") -> exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                        path.endsWith(".mpd") -> exchange.responseHeaders.add("Content-Type", "application/dash+xml")
                    }
                    exchange.responseHeaders.add("Accept-Ranges", "bytes")
                    val first = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                    if (range != null) exchange.responseHeaders.add("Content-Range", "bytes $first-${body.lastIndex}/${body.size}")
                    exchange.sendResponseHeaders(if (range == null) 200 else 206, (body.size - first).toLong())
                    val _ = runCatching { exchange.responseBody.use { it.write(body, first, body.size - first) } }
                }
            }
            this.executor = this@Server.executor
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}"

        /** What was asked since the last call, once the server is quiet: a cancelled request can still arrive late. */
        fun take(): List<String> {
            do {
                val before = asked.size
                Thread.sleep(QUIET_MILLIS)
            } while (asked.size != before)
            return asked.toList().also { asked.clear() }
        }

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }

        private companion object {
            const val QUIET_MILLIS = 300L
        }
    }

    private fun fixtures(kind: String, marker: String): File = requireTestMedia(
        sequenceOf(
            System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, kind) },
            File("testmedia/$kind"),
            File("../testmedia/$kind"),
        ).filterNotNull().firstOrNull { File(it, marker).isFile },
        "testmedia/$kind/$marker is missing; run scripts/testmedia.sh",
    )

    private fun openStore(directory: File): SegmentStore =
        assertNotNull(fileDownloadStore(directory.path), "the directory gave no download store")

    /**
     * Downloads [uri] in two runs over [directory]: the first stops once half the resources are in,
     * and a new store over the same directory finishes it. Returns every path the server was asked
     * for, in both runs, and checks that the second run fetched nothing the first had stored whole.
     */
    private suspend fun downloadInTwoRuns(server: Server, directory: File, uri: String, selection: DownloadSelection): List<String> {
        val item = MediaItem(uri)
        val (half, stopped) = openStore(directory).let { store ->
            try {
                val stopped = KiteDownloads.download(item, selection, store).first { it.resourcesTotal > 0 && it.resourcesDone * 2 >= it.resourcesTotal }
                val status = assertNotNull(KiteDownloads.status(item, store), "a stopped download has no status")
                assertFalse(status.finished, "a download stopped half way reads as finished: $status")
                assertTrue(status.resourcesDone >= stopped.resourcesDone, "the status lost what was stored: $status after $stopped")
                stopped to status
            } finally {
                store.close()
            }
        }
        val first = server.take()
        val last: DownloadProgress = openStore(directory).let { store ->
            try {
                KiteDownloads.download(item, selection, store).last().also {
                    assertEquals(it, KiteDownloads.status(item, store), "the status after the download")
                }
            } finally {
                store.close()
            }
        }
        val second = server.take()
        assertTrue(last.finished, "the resumed download did not finish: $last")
        assertEquals(half.resourcesTotal, last.resourcesTotal, "the two runs listed different resources")
        val segment = Regex("""\.(ts|m4s|key)$""")
        val fetched = second.filter { segment.containsMatchIn(it) }
        assertEquals(fetched.distinct(), fetched, "the resumed download fetched a segment twice")
        // The first run was cut off in the middle of a few segments (#1356), and those are finished here.
        val missing = last.resourcesTotal - stopped.resourcesDone
        assertTrue(fetched.size <= missing, "$missing resources were missing, and the resumed download fetched ${fetched.size}: $fetched")
        assertTrue(fetched.count { it in first } <= 4, "the resumed download fetched segments the first run had stored: $fetched after $first")
        return first + second
    }

    /** Plays [uri] offline from [directory]: past 1.5 s, then from [seekTo] to the end. Returns the pictures. */
    private suspend fun playOffline(directory: File, uri: String, seekTo: Duration, own: MediaIoResolver? = null): List<Picture> {
        val store = openStore(directory)
        val backend = ObservedBackend()
        val output = CapturingOutput()
        val screen = CapturingScreen()
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(backend, output),
                network = NetworkConfig(ioResolver = own, downloadStore = store, offline = own == null),
                hardwareDecode = HwdecPolicy.Off,
                buffer = BufferPolicy(totalDuration = 4.seconds, stallTimeout = 10.seconds),
                progressInterval = 20.milliseconds,
            ),
        )
        try {
            withTimeout(15.seconds) {
                player.attachRendererAndAwait(screen)
                player.open(MediaItem(uri))
            }
            player.play()
            await("at the start", player, output) { player.position() >= 1500.milliseconds && screen.pictures.count { it.ptsMicros in 0L..1_500_000L } >= 10 }
            withTimeout(15.seconds) { player.seek(seekTo, SeekMode.Precise) }
            await("at the end", player, output) { player.state.value.status == PlaybackStatus.Ended }
            val after = screen.pictures.count { it.ptsMicros >= seekTo.inWholeMicroseconds }
            assertTrue(after >= 30, "only $after pictures after the seek to $seekTo")
            return screen.pictures.toList()
        } finally {
            backend.source.get()?.interrupt()
            val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
            output.close()
            screen.close()
            store.close()
        }
    }

    private suspend fun await(phase: String, player: KitePlayer, output: CapturingOutput, ready: () -> Boolean) {
        val reached = withTimeoutOrNull(30.seconds) {
            while (true) {
                output.failure.get()?.let { throw AssertionError("the sound device failed $phase", it) }
                check(player.state.value.error == null) { "the player failed $phase: ${player.state.value.error}" }
                if (ready()) break
                delay(10)
            }
            true
        }
        assertTrue(reached == true, "the player did not get there $phase: ${player.state.value}, ${player.progress.value}")
    }

    @Test
    fun anHlsRenditionDownloadedInTwoRunsPlaysOfflineToTheEndAndSeeks() = runBlocking {
        val media = fixtures("hls", "ts.m3u8")
        val directory = Files.createTempDirectory("kite-downloads").toFile()
        try {
            Server(media).use { server ->
                val uri = "${server.root}/ts.m3u8"
                val asked = downloadInTwoRuns(server, directory, uri, DownloadSelection(maxVideoHeight = 180))
                assertTrue(asked.any { it.startsWith("ts-0-") }, "the 180 line variant was not downloaded: $asked")
                assertEquals(emptyList(), asked.filter { it.startsWith("ts-1") }, "the variant above 180 lines was downloaded")
                val pictures = playOffline(directory, uri, seekTo = 8.seconds)
                assertEquals(emptyList(), server.take(), "the offline player asked the server")
                assertEquals(setOf(VideoSize(320, 180)), pictures.map { it.size }.toSet(), "the pictures of another rendition")
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun anAppWithItsOwnReaderPlaysWhatItDownloaded() = runBlocking {
        val media = fixtures("dash", "separate.mpd")
        val directory = Files.createTempDirectory("kite-downloads").toFile()
        try {
            Server(media).use { server ->
                val uri = "${server.root}/separate.mpd"
                val asked = CopyOnWriteArrayList<String>()
                val network = KtorMediaIoResolver()
                val own = MediaIoResolver { address ->
                    asked += address
                    network.resolve(address)
                }
                val store = openStore(directory)
                val last = KiteDownloads.download(MediaItem(uri), store = store, reader = own).last()
                store.close()
                assertTrue(last.finished, "$last")
                assertEquals(uri, asked.first())
                asked.clear()
                val _ = server.take()
                val _ = playOffline(directory, uri, seekTo = 64.seconds, own = own)
                assertEquals(emptyList(), asked, "the app's reader was asked for a stored film")
                assertEquals(emptyList(), server.take(), "the player asked the server")
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aDashRenditionDownloadedInTwoRunsPlaysOfflineToTheEndAndSeeks() = runBlocking {
        val media = fixtures("dash", "separate.mpd")
        val directory = Files.createTempDirectory("kite-downloads").toFile()
        try {
            Server(media).use { server ->
                val uri = "${server.root}/separate.mpd"
                val asked = downloadInTwoRuns(server, directory, uri, DownloadSelection(maxVideoHeight = 180))
                assertTrue(asked.any { it.startsWith("separate-0-") } && asked.any { it.startsWith("separate-2-") }, "the picture or the sound was not downloaded: $asked")
                assertEquals(emptyList(), asked.filter { it.startsWith("separate-1-") }, "the representation above 180 lines was downloaded")
                val pictures = playOffline(directory, uri, seekTo = 66.seconds)
                assertEquals(emptyList(), server.take(), "the offline player asked the server")
                assertEquals(setOf(VideoSize(320, 180)), pictures.map { it.size }.toSet(), "the pictures of another representation")
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    /** #1886: the sound of a film plays to its end offline, with no screen and nothing asked of the server. */
    @Test
    fun aDownloadOfTheSoundAlonePlaysOfflineToItsEnd() = runBlocking {
        for ((kind, name) in listOf("hls" to "alt.m3u8", "dash" to "separate.mpd")) {
            val directory = Files.createTempDirectory("kite-downloads").toFile()
            try {
                Server(fixtures(kind, name)).use { server ->
                    val film = MediaItem("${server.root}/$name")
                    openStore(directory).let { store ->
                        try {
                            val last = KiteDownloads.download(film, DownloadSelection(picture = DownloadPicture.OnlyIfNeeded), store).last()
                            assertTrue(last.finished && last.pictureLeftOut, "$last")
                        } finally {
                            store.close()
                        }
                    }
                    val pictures = if (kind == "hls") listOf("alt-0") else listOf("separate-0-", "separate-1-")
                    assertEquals(emptyList(), server.take().filter { asked -> pictures.any(asked::startsWith) }, "a picture was downloaded")
                    val store = openStore(directory)
                    val backend = ObservedBackend()
                    val output = CapturingOutput()
                    val player = KitePlayer.create(PlayerConfig(backends = Backends(backend, output), network = NetworkConfig(downloadStore = store, offline = true)))
                    try {
                        withTimeout(15.seconds) { player.open(film) }
                        val tracks = player.state.value.tracks
                        assertEquals(0 to 1, tracks.video.size to tracks.audio.size, "$tracks")
                        val length = assertNotNull(player.state.value.duration)
                        assertTrue(length > 5.seconds, "$length")
                        withTimeout(15.seconds) { player.seek(length - 3.seconds, SeekMode.Precise) }
                        player.play()
                        await("at the end of $name", player, output) { player.state.value.status == PlaybackStatus.Ended }
                        assertEquals(emptyList(), server.take(), "the offline player asked the server")
                    } finally {
                        backend.source.get()?.interrupt()
                        val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
                        output.close()
                        store.close()
                    }
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    /** #1725: a film with a cover and a subtitle file plays from the list of a new store, with both of them and no server. */
    @Test
    fun aFilmFromTheListOfANewStorePlaysWithItsCoverAndSubtitles() = runBlocking {
        val media = Files.createTempDirectory("kite-film").toFile()
        val directory = Files.createTempDirectory("kite-downloads").toFile()
        try {
            val hls = fixtures("hls", "ts.m3u8")
            hls.listFiles().orEmpty().filter { it.name.startsWith("ts") }.forEach { it.copyTo(File(media, it.name)) }
            File(media, "en.srt").writeText("1\n00:00:00,000 --> 00:00:08,000\nHello from the disk\n")
            val picture = java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB)
            check(javax.imageio.ImageIO.write(picture, "png", File(media, "cover.png")))
            Server(media).use { server ->
                val film = MediaItem(
                    "${server.root}/ts.m3u8",
                    title = "The Lighthouse",
                    cover = CoverSource("${server.root}/cover.png"),
                    externalSubtitles = listOf(SubtitleSource("${server.root}/en.srt", language = "en", selectImmediately = true)),
                )
                val store = openStore(directory)
                assertTrue(KiteDownloads.download(film, DownloadSelection(maxVideoHeight = 180), store).last().finished)
                store.close()
            }
            val store = openStore(directory)
            val found = KiteDownloads.downloaded(store).single()
            val backend = KiteFFmpegMediaBackend()
            val output = CapturingOutput()
            val player = KitePlayer.create(PlayerConfig(backends = Backends(backend, output), network = NetworkConfig(downloadStore = store, offline = true)))
            try {
                withTimeout(15.seconds) { player.open(found.item) }
                player.play()
                await("with the subtitle", player, output) { player.subtitleCues.value.any { "Hello from the disk" in it.toString() } }
                await("with the cover", player, output) { player.coverArt.value != null }
                assertEquals("The Lighthouse", player.state.value.media?.title)
                assertEquals(emptyList(), player.warningHistory().map { it.warning }.filterNot { it is PlaybackWarning.TrackDeselected || it is PlaybackWarning.HardwareDecodeUnavailable })
            } finally {
                val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
                output.close()
                store.close()
            }
        } finally {
            directory.deleteRecursively()
            media.deleteRecursively()
        }
    }

    /** #1527: the pictures of the seek bar at five positions, with the server gone. */
    @Test
    fun theSeekBarPicturesComeFromTheStore() = runBlocking {
        val hls = fixtures("hls", "ts.m3u8")
        val dash = fixtures("dash", "separate.mpd")
        for (kind in listOf("hls", "dash")) {
            val media = Files.createTempDirectory("kite-film").toFile()
            val directory = Files.createTempDirectory("kite-downloads").toFile()
            try {
                for (at in 1..20) File(media, "tile-$at.jpg").writeBytes(byteArrayOf(-1, -40, -1, at.toByte()))
                val name = if (kind == "hls") {
                    hls.listFiles().orEmpty().filter { it.name.startsWith("ts") }.forEach { it.copyTo(File(media, it.name)) }
                    File(media, "tiles.m3u8").writeText(
                        "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-IMAGES-ONLY\n" +
                            (1..3).joinToString("") { "#EXTINF:4,\n#EXT-X-TILES:RESOLUTION=160x90,LAYOUT=2x1,DURATION=2\ntile-$it.jpg\n" } + "#EXT-X-ENDLIST\n",
                    )
                    File(media, "ts.m3u8").appendText("\n#EXT-X-IMAGE-STREAM-INF:BANDWIDTH=1000,RESOLUTION=160x90,CODECS=\"jpeg\",URI=\"tiles.m3u8\"\n")
                    "ts.m3u8"
                } else {
                    dash.listFiles().orEmpty().filter { it.name.startsWith("separate") }.forEach { it.copyTo(File(media, it.name)) }
                    val set = "<AdaptationSet mimeType=\"image/jpeg\"><SegmentTemplate media=\"tile-\$Number\$.jpg\" duration=\"4\" startNumber=\"1\"/>" +
                        "<Representation id=\"tiles\" bandwidth=\"100\" width=\"320\" height=\"90\">" +
                        "<EssentialProperty schemeIdUri=\"http://dashif.org/thumbnail_tile\" value=\"2x1\"/></Representation></AdaptationSet></Period>"
                    val manifest = File(media, "separate.mpd")
                    manifest.writeText(manifest.readText().replaceFirst("</Period>", set))
                    "separate.mpd"
                }
                val film = Server(media).use { server ->
                    val film = MediaItem("${server.root}/$name")
                    val store = openStore(directory)
                    val last = KiteDownloads.download(film, DownloadSelection(maxVideoHeight = 180), store).last()
                    store.close()
                    assertTrue(last.finished, "$last")
                    film
                }
                val store = openStore(directory)
                val output = CapturingOutput()
                val player = KitePlayer.create(
                    PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output), network = NetworkConfig(downloadStore = store, offline = true)),
                )
                try {
                    withTimeout(15.seconds) { player.open(film) }
                    for (seconds in listOf(0, 3, 5, 8, 11)) {
                        val picture = assertNotNull(withTimeout(10.seconds) { player.thumbnailAt(seconds.seconds) }, "$kind has no picture at $seconds s")
                        assertEquals(seconds / 4 + 1, picture.image.last().toInt(), "the picture of $kind at $seconds s")
                        assertEquals(if (seconds % 4 < 2) 0 else 160, picture.x)
                    }
                } finally {
                    val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
                    output.close()
                    store.close()
                }
            } finally {
                directory.deleteRecursively()
                media.deleteRecursively()
            }
        }
    }

    @Test
    fun anItemNeverDownloadedFailsOfflineAsNotDownloadedWithItsAddressCut() = runBlocking {
        val directory = Files.createTempDirectory("kite-downloads").toFile()
        val store = openStore(directory)
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(ObservedBackend(), CapturingOutput()),
                network = NetworkConfig(downloadStore = store, offline = true),
            ),
        )
        try {
            val uri = "http://127.0.0.1:9/lessons/week-2.m3u8?token=SECRET"
            val failure = runCatching { withTimeout(15.seconds) { player.open(MediaItem(uri)) } }.exceptionOrNull()
            val error = assertIs<PlaybackError.NotDownloaded>((failure as? PlaybackException)?.error ?: player.state.value.error, "the open of $failure")
            assertEquals(uri, error.uri)
            assertFalse("SECRET" in error.toString(), error.toString())
            assertTrue("week-2.m3u8" in error.message, error.message)
            assertNull(KiteDownloads.status(MediaItem(uri), store), "an item never downloaded has a status")
        } finally {
            val _ = runCatching { withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } } }
            store.close()
            directory.deleteRecursively()
        }
    }
}
