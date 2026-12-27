package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.io.ofPath
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A stream in a folder gives what the same files give behind a web server (#1901). */
class StreamInFolderTest {
    private val media = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
        .first { File(it, "hls").isDirectory }.absoluteFile
    private val folder = Files.createTempDirectory("kite folder %41").toFile()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val file = File(media, exchange.requestURI.path).takeIf { it.isFile }
            val body = file?.readBytes()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            body?.let { exchange.responseBody.write(it) }
            exchange.close()
        }
        start()
    }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        folder.deleteRecursively()
    }

    @Test
    fun aFolderGivesTheTracksOfAServer() {
        for (stream in listOf("hls/tiers.m3u8", "hls/ladder.m3u8", "hls/alt.m3u8", "dash/separate.mpd", "dash/periods-ladder.mpd")) {
            val served = tracksOf(MediaItem("http://127.0.0.1:${server.address.port}/$stream"))
            assertTrue(served.variants.isNotEmpty() || served.audio.isNotEmpty(), stream)
            for (item in waysTo(File(media, stream))) assertEquals(shown(served), shown(tracksOf(item)), "$stream as $item")
        }
    }

    @Test
    fun aNameWithASpaceAndAPercentSignIsFound() {
        for (name in listOf("separate", "ladder")) copy(if (name == "ladder") "hls" else "dash", name)
        File(folder, "ladder-0.m3u8").renameTo(File(folder, "one quality %41.m3u8"))
        val master = File(folder, "ladder.m3u8")
        for (written in listOf("one quality %41.m3u8", "one%20quality%20%2541.m3u8")) {
            master.writeText(File(media, "hls/ladder.m3u8").readText().replace("ladder-0.m3u8", written))
            assertEquals(3, tracksOf(MediaItem(master.path, demux = DemuxPolicy(variant = 0))).variants.size, written)
        }
        assertEquals(2, tracksOf(MediaItem(File(folder, "separate.mpd").path)).variants.size)
    }

    @Test
    fun aFolderWhoseNameHasTheMarksOfAnAddressGivesEveryTrack() {
        val named = File(folder, "is it #1? 50%25").apply { mkdir() }
        for ((from, name) in listOf("hls" to "alt.m3u8", "hls" to "tiers.m3u8", "dash" to "separate.mpd")) {
            File(media, from).listFiles().orEmpty().filter { it.name.startsWith(name.substringBefore('.')) }.forEach { it.copyTo(File(named, it.name)) }
            val whole = shown(tracksOf(MediaItem(File(media, "$from/$name").path)))
            for (item in waysTo(File(named, name))) assertEquals(whole, shown(tracksOf(item)), "$item")
        }
    }

    /** A playlist from anywhere must not read the other files of the disk. */
    @Test
    fun aFileOutsideOfTheFolderIsRefused() {
        copy("hls", "alt")
        val inside = File(folder, "inside").apply { mkdir() }
        val master = File(folder, "alt.m3u8").readText()
        File(inside, "up.m3u8").writeText(master.replace("alt-", "../alt-"))
        File(inside, "whole.m3u8").writeText(master.replace("alt-", "${folder.path}/alt-"))
        for (file in folder.listFiles().orEmpty().filter { it.name.startsWith("alt-") }) Files.createSymbolicLink(File(inside, file.name).toPath(), file.toPath())
        File(inside, "link.m3u8").writeText(master)
        for (name in listOf("up", "whole", "link")) {
            val file = File(inside, "$name.m3u8")
            for (item in waysTo(file)) {
                val error = assertIs<PlaybackError.SourceUnavailable>(failureOf(item), name)
                assertTrue("outside of the folder" in error.message, error.message)
            }
            val allowed = MediaItem(file.name, io = MediaIo.ofPath(file.toPath(), folder.toPath()))
            assertEquals(null, failureOf(allowed), "$name with the wider folder")
        }
    }

    /** A playlist on disk names a stream on a server only when the app allows it. */
    @Test
    fun aPlaylistInAFolderReachesAServerOnlyWhenAllowed() {
        val address = "http://127.0.0.1:${server.address.port}"
        File(folder, "saved.m3u8").writeText(File(media, "hls/alt.m3u8").readText().replace("alt-", "$address/hls/alt-"))
        File(folder, "media.m3u8").writeText(File(media, "hls/ts-0.m3u8").readText().replace("ts-0-", "$address/hls/ts-0-"))
        for (name in listOf("media.m3u8", "saved.m3u8")) {
            val path = File(folder, name).path
            val error = assertIs<PlaybackError.SourceUnavailable>(failureOf(MediaItem(path)), name)
            assertTrue("outside of the folder" in error.message, error.message)
            assertEquals(null, failureOf(MediaItem(path, openOptions = mapOf("protocol_whitelist" to "file,http,tcp"))), name)
        }
    }

    @Test
    fun aMissingFileIsUnavailable() {
        for (name in listOf("gone.m3u8", "gone.mpd")) assertIs<PlaybackError.SourceUnavailable>(failureOf(MediaItem(File(folder, name).path)), name)
        copy("dash", "separate")
        folder.listFiles().orEmpty().filter { "-init" in it.name }.forEach { it.delete() }
        val error = assertIs<PlaybackError.SourceUnavailable>(failureOf(MediaItem(File(folder, "separate.mpd").path)))
        assertTrue("-init" in error.message, error.message)
    }

    private fun copy(from: String, name: String) =
        File(media, from).listFiles().orEmpty().filter { it.name.startsWith(name) }.forEach { it.copyTo(File(folder, it.name)) }

    private fun waysTo(file: File) = listOf(MediaItem(file.path), MediaItem(file.toURI().toString()), MediaItem(file.name, io = MediaIo.ofPath(file.toPath())))

    private fun shown(tracks: Tracks) = listOf(tracks.variants, tracks.selectedVariant, tracks.audio, tracks.video, tracks.subtitles)

    private fun failureOf(item: MediaItem): PlaybackError? = try {
        val _ = tracksOf(item)
        null
    } catch (failure: PlaybackException) {
        failure.error
    }

    private fun tracksOf(item: MediaItem): Tracks = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))
        try {
            withTimeout(60.seconds) { player.open(item) }
            player.state.value.tracks
        } finally {
            player.closeAndAwait()
        }
    }
}
