package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * With a proxy set, the FFmpeg backend never lets FFmpeg's own network protocols connect past it
 * (#1005). Only the http reader goes through the proxy, which `ProxyHttpReaderTest` checks (#703).
 * A local file and an item with a reader still open.
 */
class ProxyRefusalTest {

    private val proxied = OpenContext(proxy = NetworkProxy("http://127.0.0.1:9", "ana", "s3cret"))

    private val clip = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "tsoffset1400.ts")

    @Test
    fun aStreamProtocolOfFFmpegIsRefusedWithoutAConnection() {
        for (scheme in listOf("tcp", "rtsp", "rtmp")) {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                server.soTimeout = 300
                val detail = refusal(MediaItem("$scheme://127.0.0.1:${server.localPort}/live/kite"))
                assertTrue(scheme in detail, detail)
                val accepted = try {
                    server.accept().close()
                    true
                } catch (_: SocketTimeoutException) {
                    false
                }
                assertFalse(accepted, "$scheme connected past the proxy")
            }
        }
    }

    @Test
    fun aDatagramProtocolOfFFmpegIsRefusedWithoutADatagramSent() {
        for (scheme in listOf("udp", "rtp")) {
            DatagramSocket(0, InetAddress.getLoopbackAddress()).use { listener ->
                listener.soTimeout = 300
                refusal(MediaItem("$scheme://127.0.0.1:${listener.localPort}"))
                val received = try {
                    listener.receive(DatagramPacket(ByteArray(2048), 2048))
                    true
                } catch (_: SocketTimeoutException) {
                    false
                }
                assertFalse(received, "$scheme sent a datagram past the proxy")
            }
        }
    }

    @Test
    fun anHttpItemThatSetsItsOwnProxyIsRefused() {
        @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
        val detail = refusal(MediaItem("http://127.0.0.1:9/live.ts", openOptions = mapOf("http_proxy" to "http://elsewhere.test:8080")))
        assertTrue("http_proxy" in detail, detail)
    }

    @Test
    fun aLocalFileThatMayReachTheNetworkIsRefused() {
        refusal(MediaItem("/streams/camera.sdp"))
        refusal(MediaItem("/streams/camera.txt", formatHint = "sdp"))
        @OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
        refusal(MediaItem(clip.path, openOptions = mapOf("protocol_whitelist" to "file,http,tcp")))
    }

    @Test
    fun aLocalFileAndAnItemWithAReaderStillOpen() = runBlocking {
        KiteFFmpegMediaBackend().open(MediaItem(clip.path), proxied).use { session ->
            assertTrue(session.source.streams.isNotEmpty())
        }
        val bytes = clip.readBytes()
        KiteFFmpegMediaBackend().open(MediaItem("https://cdn.test/live.ts", io = MediaIoFactory { Bytes(bytes) }), proxied).use { session ->
            assertTrue(session.source.streams.isNotEmpty())
        }
    }

    private fun refusal(item: MediaItem): String {
        val failure = assertFailsWith<PlaybackException>(item.uri) {
            runBlocking { KiteFFmpegMediaBackend().open(item, proxied).close() }
        }
        val error = assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "${item.uri} failed with ${failure.error}")
        assertFalse("s3cret" in error.detail, error.detail)
        return error.detail
    }

    private class Bytes(private val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position.toInt()
        }

        override fun close() {}
    }
}
