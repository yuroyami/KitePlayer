package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.IoCachePolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * With [NetworkConfig.proxy] set, the automatic transport sends every request of an http item
 * through the proxy, playlist and segments alike (#703). The item names a host that only the
 * proxy knows, so a direct connection would fail.
 */
@OptIn(ExperimentalAtomicApi::class)
class ProxyPassThroughTest {

    private val segments = listOf(ByteArray(30_000) { (it * 5).toByte() }, ByteArray(12_345) { (it * 11).toByte() })

    @Test
    fun anHttpPlaylistAndItsSegmentsPlayThroughTheProxy(): Unit = runBlocking {
        val run = play(username = null, password = null)
        val got = checkNotNull(run.received) { "the backend got no reader; proxy log ${run.log}" }
        segments.indices.forEach { assertContentEquals(segments[it], got[it], "segment $it") }
        assertEquals(run.asked, run.log.map { it.substringAfter("http://origin.kite.test") }, "a request reached the origin past the proxy")
        assertEquals(listOf("/list.m3u8", "/seg0.ts", "/seg1.ts"), run.asked.distinct())
    }

    /**
     * OkHttp answers the proxy's 407 with the login. Darwin cannot send it, so there the item fails
     * with [PlaybackError.ConfigurationInvalid] and nothing reaches the proxy or the origin.
     */
    @Test
    fun aProxyLoginIsAnsweredOrTheItemFailsClosed(): Unit = runBlocking {
        val run = play(username = "ana", password = "s3cret")
        if (clientSendsProxyLogin) {
            val got = checkNotNull(run.received) { "the backend got no reader; proxy log ${run.log}" }
            segments.indices.forEach { assertContentEquals(segments[it], got[it], "segment $it") }
            assertTrue(run.log.first().startsWith("407 "), "the proxy did not ask for its login first: ${run.log}")
            val carried = run.log.filterNot { it.startsWith("407 ") }.map { it.substringAfter("http://origin.kite.test") }
            assertEquals(run.asked, carried, "a request reached the origin past the proxy")
            assertEquals(listOf("/list.m3u8", "/seg0.ts", "/seg1.ts"), run.asked.distinct())
        } else {
            assertNull(run.received, "the item played without the proxy's login")
            val failure = assertIs<PlaybackException>(run.failure, "the open did not fail: ${run.failure}")
            val error = assertIs<PlaybackError.ConfigurationInvalid>(failure.error, "the open failed with ${failure.error}")
            assertFalse("s3cret" in error.detail, error.detail)
            assertEquals(emptyList(), run.log, "a request went out")
            assertEquals(emptyList(), run.asked, "a request reached the origin")
        }
    }

    private class Run(val received: List<ByteArray>?, val failure: Throwable?, val log: List<String>, val asked: List<String>)

    private suspend fun play(username: String?, password: String?): Run = withTimeout(30_000) {
        val playlist = "#EXTM3U\n#EXTINF:4,\nseg0.ts\n#EXTINF:4,\nseg1.ts\n#EXT-X-ENDLIST\n".encodeToByteArray()
        val asked = AtomicReference(listOf<String>())
        fun note(what: String) {
            while (true) {
                val old = asked.load()
                if (asked.compareAndSet(old, old + what)) return
            }
        }
        val origin = embeddedServer(CIO, port = 0) {
            routing {
                get("/list.m3u8") {
                    note("/list.m3u8")
                    call.respondBytes(playlist)
                }
                segments.forEachIndexed { n, bytes ->
                    get("/seg$n.ts") {
                        note("/seg$n.ts")
                        call.respondBytes(bytes)
                    }
                }
            }
        }.start(wait = false)
        val originPort = origin.engine.resolvedConnectors().first().port
        val proxy = TestProxy(mapOf("origin.kite.test:80" to originPort), username, password)
        var received: List<ByteArray>? = null
        val backend = object : MediaBackend {
            override suspend fun open(media: MediaItem): BackendSession {
                val io = checkNotNull(media.io).open()
                readAll(io)
                received = (0..1).map { n ->
                    checkNotNull(io.openRelated("http://origin.kite.test/seg$n.ts")).use { readAll(it) }
                }
                error("fixture has no decoder")
            }
        }
        val player = KitePlayer.create(
            PlayerConfig(
                backends = Backends(backend, NoOutput),
                network = NetworkConfig(
                    ioCache = IoCachePolicy(enabled = false),
                    proxy = NetworkProxy("http://127.0.0.1:${proxy.port}", username, password),
                ),
            ),
        )
        try {
            val failure = runCatching { player.open(MediaItem("http://origin.kite.test/list.m3u8")) }.exceptionOrNull()
            Run(received, failure, proxy.log, asked.load())
        } finally {
            player.closeAndAwait()
            proxy.close()
            origin.stop(100, 500)
        }
    }

    private suspend fun readAll(io: MediaIo): ByteArray {
        var out = ByteArray(0)
        val chunk = ByteArray(8_192)
        while (true) {
            val count = io.read(chunk, 0, chunk.size)
            if (count < 0) return out
            out += chunk.copyOf(count)
        }
    }

    private object NoOutput : OutputBackend {
        override val clock: MonotonicClock = MonotonicClock.System
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String = "unused test output"
            override suspend fun create(): AudioSink = error("fixture never decodes")
        }
    }
}
