package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The content behind an entry of an HLS stream's session data is reached as the segments of the stream are (#1590). */
class SessionDataLoadTest {
    private val media = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
        .first { File(it, "hls").isDirectory }.absoluteFile
    private val folder = Files.createTempDirectory("kite-session-data").toFile()
    private val inside = File(folder, "inside").apply { mkdir() }

    /** The requests for session data, each with its login and its cookie. */
    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** Serves [inside], and takes the login and the cookie of the main playlist on everything below `/closed`. */
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val login = exchange.requestHeaders.getFirst("Authorization")
            val cookie = exchange.requestHeaders.getFirst("Cookie")
            if (path.endsWith(".json")) asked += "$path $login $cookie"
            val allowed = !path.startsWith("/closed") || login == LOGIN && (path.endsWith("master.m3u8") || cookie == "seat=7")
            val body = File(inside, path.substringAfterLast('/')).takeIf { it.isFile && allowed }?.readBytes()
            if (path.endsWith("master.m3u8")) exchange.responseHeaders.add("Set-Cookie", "seat=7; Path=/")
            exchange.sendResponseHeaders(if (!allowed) 401 else if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            body?.let { exchange.responseBody.write(it) }
            exchange.close()
        }
        start()
    }
    private val address = "127.0.0.1:${server.address.port}"

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        folder.deleteRecursively()
    }

    /** A main playlist with one entry for each of [addresses], beside its one quality. */
    private fun write(vararg addresses: String): File {
        for (file in File(media, "hls").listFiles().orEmpty().filter { it.name.startsWith("ts-0") }) file.copyTo(File(inside, file.name), overwrite = true)
        File(inside, "lyrics.json").writeText("a line")
        return File(inside, "master.m3u8").apply {
            writeText(
                "#EXTM3U\n" + addresses.withIndex().joinToString("") { (at, it) -> "#EXT-X-SESSION-DATA:DATA-ID=\"d$at\",URI=\"$it\"\n" } +
                    "#EXT-X-STREAM-INF:BANDWIDTH=500000,RESOLUTION=320x180\nts-0.m3u8\n",
            )
        }
    }

    /** What each entry of [item] loads, or the error that it gives. */
    private fun loaded(item: MediaItem, network: NetworkConfig = NetworkConfig()): List<Any> = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), network = network))
        try {
            withTimeout(60.seconds) {
                player.open(item)
                player.state.value.sessionData.map { entry ->
                    try {
                        player.loadSessionData(entry).decodeToString()
                    } catch (failure: PlaybackException) {
                        failure.error
                    }
                }
            }
        } finally {
            player.closeAndAwait()
        }
    }

    /** A playlist on disk can come from anywhere, so it names no file outside of its folder and no server. */
    @Test
    fun aPlaylistOnDiskNamesOnlyTheFilesOfItsFolder() {
        val secret = File(folder, "secret.json").apply { writeText("a password") }
        Files.createSymbolicLink(File(inside, "link.json").toPath(), secret.toPath())
        val master = write("lyrics.json", "../secret.json", secret.path, secret.toURI().toString(), "link.json", "http://$address/lyrics.json")
        for (item in listOf(MediaItem(master.path), MediaItem(master.toURI().toString()))) {
            val answers = loaded(item)
            assertEquals("a line", answers.first())
            for (answer in answers.drop(1)) assertIs<PlaybackError.SourceUnavailable>(answer, "$answers")
        }
        assertEquals(emptyList(), asked.toList(), "a playlist on disk reached a server")
    }

    /** The login in the item's address and the cookie of its server go along, as they do to the segments. */
    @Test
    fun theLoginAndTheCookieOfTheStreamGoAlong() {
        val _ = write("lyrics.json", "gone.json")
        val (found, gone) = loaded(MediaItem("http://viewer:door@$address/closed/master.m3u8"))
        assertEquals("a line", found)
        assertEquals(404, assertIs<PlaybackError.SourceUnavailable>(gone).httpStatus)
        assertEquals(listOf("/closed/lyrics.json $LOGIN seat=7", "/closed/gone.json $LOGIN seat=7"), asked.toList())
    }

    /** The app can tell a file that the server does not have from a server that does not answer. */
    @Test
    fun theAnswerOfTheServerIsInTheError() {
        val _ = write("gone.json")
        val gone = loaded(MediaItem("http://$address/open/master.m3u8")).single()
        assertEquals(404, assertIs<PlaybackError.SourceUnavailable>(gone).httpStatus)
    }

    /** A scheme of the app's own is read by the reader that its resolver gave for the stream. */
    @Test
    fun anAddressOfTheAppsOwnSchemeLoads() {
        val _ = write("lyrics.json")
        class Files(private val name: String, private val io: MediaIo) : MediaIo by io {
            override val location: String get() = "app://film/$name"
            override suspend fun openRelated(uri: String): MediaIo? = open(uri)
            override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = open(uri)?.also { it.seek(offset) }
            suspend fun open(uri: String): MediaIo? =
                File(inside, uri.substringAfterLast('/')).takeIf { it.isFile && uri.startsWith("app://film/") }
                    ?.let { file -> MediaIo.ofBytes(file.readBytes()).open()?.let { Files(file.name, it) } }
        }
        val resolver = MediaIoResolver { uri -> MediaIo.ofBytes(ByteArray(0)).open()?.let { Files("", it) }?.open(uri) }
        assertEquals(listOf<Any>("a line"), loaded(MediaItem("app://film/master.m3u8"), NetworkConfig(ioResolver = resolver)))
    }

    private companion object {
        /** `viewer:door`, as HTTP writes it. */
        const val LOGIN = "Basic dmlld2VyOmRvb3I="
    }
}
