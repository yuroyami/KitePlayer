package io.github.yuroyami.kiteplayer.ffmpeg

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteffmpeg.FFmpeg
import io.github.yuroyami.kiteffmpeg.FFmpegLogLevel
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KiteTrace
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Every scheme of Common Encryption, in files that [Mp4Encryptor] writes, and the whole player on them (#1514). */
class ProtectedSchemesTest {

    private val pictureKey = ContentKey("9eb4050de44b4802932e27d75083e266", "166634c675823c235a4a9446fad52e4d")
    private val soundKey = ContentKey("0c0a0fe1d2c3b4a5968778695a4b3c2d", "f0e1d2c3b4a5968778695a4b3c2d1e0f")
    private val bothKeys = DrmConfig(mapOf(pictureKey.id to pictureKey.key, soundKey.id to soundKey.key))

    private fun clip(name: String): File {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        return File(dir, name).also { requireTestMedia(it.isFile, "testmedia is missing $name; run scripts/testmedia.sh") }
    }

    private val clear = clip("protected-clear.mp4").readBytes()

    private fun protected(scheme: CencScheme): ByteArray =
        Mp4Encryptor(scheme, mapOf("vide" to pictureKey, "soun" to soundKey)).encrypt(clear)

    private fun item(bytes: ByteArray, drm: DrmConfig?, start: Duration? = null) =
        MediaItem("memory://film.mp4", io = MediaIo.ofBytes(bytes), drm = drm, startPosition = start)

    private fun player() = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))

    @Test
    fun everySchemePlaysWithOneKeyForEachTrack() = runBlocking {
        val expected = decodeItem(item(clear, drm = null))
        for (scheme in CencScheme.entries) {
            val bytes = protected(scheme)
            assertEquals(expected, decodeItem(item(bytes, bothKeys)), "$scheme")
            // With no key at all the file is noise, so the comparison above proves the decryption.
            val scrambled = runCatching { decodeItem(item(bytes, drm = null)) }.getOrNull()
            assertNotEquals(expected.sound, scrambled?.sound, "$scheme left the sound clear")
            assertNotEquals(expected.pictures, scrambled?.pictures, "$scheme left the picture clear")
        }
    }

    @Test
    fun theKeyOfOneTrackIsNotEnough() = runBlocking {
        for (scheme in CencScheme.entries) {
            for ((given, missing) in listOf(pictureKey to soundKey, soundKey to pictureKey)) {
                val drm = DrmConfig(mapOf(given.id to given.key))
                val failure = assertFailsWith<PlaybackException>("$scheme") { decodeItem(item(protected(scheme), drm)) }
                assertEquals(PlaybackError.DrmKeyMissing("memory://film.mp4", missing.id), failure.error, "$scheme")
            }
        }
    }

    @Test
    fun aProtectedFilePlaysFromAnAddress() = runBlocking {
        val bytes = protected(CencScheme.cbcs)
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/film.mp4") { exchange ->
                val from = exchange.requestHeaders.getFirst("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull()
                exchange.responseHeaders.add("Accept-Ranges", "bytes")
                if (from != null) exchange.responseHeaders.add("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                val start = from ?: 0
                exchange.sendResponseHeaders(if (from == null) 200 else 206, (bytes.size - start).toLong())
                // FFmpeg drops a connection when it seeks.
                val _ = runCatching { exchange.responseBody.use { it.write(bytes, start, bytes.size - start) } }
                exchange.close()
            }
            executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
            start()
        }
        try {
            val address = "http://127.0.0.1:${server.address.port}/film.mp4"
            assertEquals(decodeItem(item(clear, drm = null)), decodeItem(MediaItem(address, drm = bothKeys)))
        } finally {
            server.stop(0)
        }
    }

    /** The error of [item] in a whole player, from the open or from the first packets after it. */
    private suspend fun failureOf(player: KitePlayer, item: MediaItem): PlaybackError {
        val opened = runCatching { withTimeout(30.seconds) { player.open(item) } }.exceptionOrNull()
        if (opened != null) return assertIs<PlaybackException>(opened).error
        player.play()
        return withTimeout(30.seconds) {
            while (player.state.value.error == null) delay(20)
            checkNotNull(player.state.value.error)
        }
    }

    @Test
    fun thePlayerFailsWithTheKeyThatIsMissing() = runBlocking {
        val other = DrmConfig(mapOf("00000000000000000000000000000001" to pictureKey.key))
        val bytes = Mp4Encryptor(CencScheme.cbcs, mapOf("vide" to pictureKey)).encrypt(clear)
        for (start in listOf(null, 1.seconds)) {
            val player = player()
            try {
                val error = failureOf(player, item(bytes, other, start))
                assertEquals(PlaybackError.DrmKeyMissing("memory://film.mp4", pictureKey.id), error, "from $start")
            } finally {
                player.closeAndAwait()
            }
        }
    }

    /** The keys stay out of every text a user could send with a bug report, FFmpeg's most talkative log included. */
    @Test
    fun noKeyReachesALogATraceOrAReport() = runBlocking {
        val said = Collections.synchronizedList(mutableListOf<String>())
        KiteLog.install { tag, message -> said += "$tag $message" }
        FFmpeg.setLogSink(FFmpegLogLevel.Trace) { _, component, message -> said += "$component $message" }
        KiteTrace.install(
            object : KiteTrace.Sink {
                override fun span(category: String, name: String, beginNanos: Long, endNanos: Long, args: Map<String, String>) {
                    said += "$category $name $args"
                }

                override fun instant(category: String, name: String, atNanos: Long, args: Map<String, String>) {
                    said += "$category $name $args"
                }
            },
            perFrame = true,
        )
        val player = player()
        try {
            val film = item(protected(CencScheme.cbcs), bothKeys)
            withTimeout(30.seconds) { player.open(film) }
            player.play()
            withTimeout(30.seconds) { while (player.state.value.status != PlaybackStatus.Ended) delay(20) }
            said += player.supportBundle()
            said += player.state.value.toString()
            // The same film with one key of the two, so an error is part of what is said.
            said += failureOf(player, film.copy(drm = DrmConfig(mapOf(pictureKey.id to pictureKey.key)))).toString()
            said += player.supportBundle()
            said += player.warningHistory().toString()
        } finally {
            KiteTrace.install(null)
            FFmpeg.setLogSink(sink = null)
            KiteLog.install(null)
            player.closeAndAwait()
        }
        assertTrue(said.size > 100, "only ${said.size} lines were heard, so the test proves nothing")
        assertTrue(said.any { soundKey.id in it }, "the missing key was named nowhere")
        for (key in listOf(pictureKey.key, soundKey.key)) {
            assertEquals(emptyList(), said.filter { it.contains(key, ignoreCase = true) }, "a key was said")
        }
    }
}
