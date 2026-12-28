@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** RTMP, RTSP over TCP and plain TCP go through a SOCKS5 proxy, and nothing else that FFmpeg reads itself does (#1577). */
class SocksStreamTest {
    private val clip = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "tsoffset1400.ts")

    /** Opens [item] through [proxy] and reads a few packets. */
    private suspend fun plays(item: MediaItem, proxy: TestSocks, username: String? = null, password: String? = null) = withTimeout(30_000) {
        val context = OpenContext(proxy = NetworkProxy("socks5h://127.0.0.1:${proxy.port}", username, password))
        KiteFFmpegMediaBackend().open(item, context).use { session ->
            assertTrue(session.source.streams.isNotEmpty())
            session.source.selectStreams(session.source.streams.map { it.index }.toSet())
            repeat(5) { assertNotNull(session.source.readPacket()).close() }
        }
    }

    private fun failure(item: MediaItem, proxy: TestSocks, username: String? = null, password: String? = null): PlaybackError =
        assertFailsWith<PlaybackException>(item.uri) { runBlocking { plays(item, proxy, username, password) } }.error

    @Test
    fun anRtspCameraPlaysThroughTheProxy(): Unit = runBlocking {
        RtspCamera(timeoutSeconds = 4).use { camera ->
            TestSocks(mapOf("cam.kite.test:554" to URI(camera.url).port)).use { proxy ->
                plays(MediaItem("rtsp://cam.kite.test/live"), proxy)
                assertEquals(listOf("name cam.kite.test:554"), proxy.asked.toList())
            }
        }
    }

    @Test
    fun anRtmpServerPlaysThroughTheProxyAndHearsItsOwnAddress(): Unit = runBlocking {
        requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        requireTestMedia(clip.takeIf { it.exists() }, "no clip")
        val port = ServerSocket(0).use { it.localPort }
        val log = File.createTempFile("rtmp", ".log")
        FFmpegProcess(
            listOf("-v", "debug", "-re", "-i", clip.path, "-c:v", "flv", "-c:a", "aac", "-f", "flv", "-listen", "1", "-timeout", "15", "rtmp://127.0.0.1:$port/live/kite"),
            log,
        ).use {
            TestSocks(mapOf("cast.kite.test:1935" to port), login = "ana:s3cret").use { proxy ->
                val item = MediaItem("rtmp://cast.kite.test/live/kite")
                var tries = 0
                // The server needs a moment before it listens.
                while (true) {
                    try {
                        plays(item, proxy, "ana", "s3cret")
                        break
                    } catch (failure: PlaybackException) {
                        if (++tries == 20) throw failure
                        delay(250)
                    }
                }
                assertEquals(setOf("name cast.kite.test:1935"), proxy.asked.toSet())
                assertTrue("rtmp://cast.kite.test/live" in proxy.said, "the server was not told the address of the item")
                assertTrue("127.0.0.1" !in proxy.said, "the server was told the address of the relay")
            }
        }
        val _ = log.delete()
    }

    @Test
    fun aTcpStreamPlaysThroughTheProxy(): Unit = runBlocking {
        requireTestMedia(clip.takeIf { it.exists() }, "no clip")
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) { runCatching { while (true) server.accept().use { it.getOutputStream().write(clip.readBytes()) } } }
            TestSocks(mapOf("cast.kite.test:9000" to server.localPort)).use { proxy ->
                plays(MediaItem("tcp://cast.kite.test:9000"), proxy)
                assertEquals(listOf("name cast.kite.test:9000"), proxy.asked.toList())
            }
        }
    }

    @Test
    fun aProxyThatDoesNotConnectSaysWhy() {
        TestSocks(emptyMap(), login = "ana:s3cret").use { proxy ->
            val item = MediaItem("rtsp://cam.kite.test/live")
            val refused = assertIs<PlaybackError.SourceUnavailable>(failure(item, proxy, "ana", "s3cret"))
            assertEquals(item.uri, refused.uri)
            assertTrue("refused the connection" in refused.message, refused.message)
            val login = assertIs<PlaybackError.SourceUnavailable>(failure(item, proxy, "ana", "wrong"))
            assertTrue("refused the login" in login.message && "wrong" !in login.message, login.message)
            val none = assertIs<PlaybackError.SourceUnavailable>(failure(item, proxy))
            assertTrue("asks for a login" in none.message, none.message)
        }
    }

    @Test
    fun anRtspServerCannotSendThePlayerPastTheProxy() {
        val direct = CopyOnWriteArrayList<String>()
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { elsewhere ->
            thread(isDaemon = true) { runCatching { while (true) elsewhere.accept().use { direct += "connected" } } }
            ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
                thread(isDaemon = true) {
                    runCatching {
                        while (true) server.accept().use { socket ->
                            val lines = socket.getInputStream().bufferedReader()
                            while (true) {
                                val number = generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.firstOrNull { it.startsWith("CSeq") } ?: break
                                socket.getOutputStream().write("RTSP/1.0 302 Found\r\n$number\r\nLocation: rtsp://127.0.0.1:${elsewhere.localPort}/live\r\n\r\n".toByteArray())
                            }
                        }
                    }
                }
                TestSocks(mapOf("cam.kite.test:554" to server.localPort)).use { proxy ->
                    val error = failure(MediaItem("rtsp://cam.kite.test/live"), proxy)
                    assertTrue("another address" in error.message, error.message)
                }
            }
        }
        assertEquals(emptyList(), direct.toList(), "FFmpeg connected past the proxy")
    }

    @Test
    fun whatAProxyCannotCarryIsRefusedBeforeAnythingConnects() {
        TestSocks(emptyMap()).use { proxy ->
            for (item in listOf(
                MediaItem("udp://127.0.0.1:9000"),
                MediaItem("rtp://127.0.0.1:9000"),
                MediaItem("http://127.0.0.1:9000/a.ts"),
                MediaItem("tcp://127.0.0.1"),
                MediaItem("tcp://127.0.0.1:9000?listen=1"),
                MediaItem("rtsp://127.0.0.1/live", openOptions = mapOf("rtsp_transport" to "udp")),
                MediaItem("rtsp://127.0.0.1/live", openOptions = mapOf("rtsp_flags" to "listen")),
            )) {
                val _ = assertIs<PlaybackError.ConfigurationInvalid>(failure(item, proxy), item.uri)
            }
            assertEquals(emptyList(), proxy.asked.toList())
        }
    }
}
