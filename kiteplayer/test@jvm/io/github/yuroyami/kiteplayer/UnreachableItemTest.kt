package io.github.yuroyami.kiteplayer

import com.sun.net.httpserver.HttpServer
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An app tells a film that is gone, a login that ended and a network that asks for one apart (#1802). */
class UnreachableItemTest {

    @Test
    fun aMissingFilmAndARefusedOneAreToldApart() {
        for (path in listOf("film.mp4", "film.m3u8", "film.mpd")) {
            val gone = assertIs<PlaybackError.SourceUnavailable>(errorOf(path, 404))
            assertEquals(SourceFailureReason.NotFound, gone.reason, path)
            assertEquals(404, gone.httpStatus, path)
            val refused = assertIs<PlaybackError.SourceUnavailable>(errorOf(path, 401))
            assertEquals(SourceFailureReason.NotAllowed, refused.reason, path)
            assertTrue("127.0.0.1" !in refused.message, refused.message)
        }
    }

    @Test
    fun aWebPageInPlaceOfTheFilmIsNamed() {
        for (path in listOf("film.mp4", "film.m3u8")) {
            val error = assertIs<PlaybackError.NotMedia>(errorOf(path, 200), path)
            assertEquals("text/html", error.contentType, "$path: $error")
            assertTrue("web page" in error.message, error.message)
        }
    }

    @Test
    fun aMissingFileOnTheDeviceIsNotFound() {
        for (address in listOf("/no/such/folder/film.mkv", "file:///no/such/folder/film.mkv")) {
            val error = assertIs<PlaybackError.SourceUnavailable>(open(address), address)
            assertEquals(SourceFailureReason.NotFound, error.reason, "$address: $error")
        }
    }

    @Test
    fun aClosedPortOfACameraIsNoAnswer() {
        val error = assertIs<PlaybackError.SourceUnavailable>(open("rtsp://127.0.0.1:9/live"))
        assertEquals(SourceFailureReason.NoAnswer, error.reason, "$error")
    }

    private fun errorOf(path: String, status: Int): PlaybackError? {
        val threads = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val page = "<!DOCTYPE html><html><body>Please sign in to the hotel network.</body></html>".encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(status, page.size.toLong())
                runCatching { exchange.responseBody.write(page) }
                exchange.close()
            }
            executor = threads
            start()
        }
        try {
            return open("http://127.0.0.1:${server.address.port}/$path")
        } finally {
            server.stop(0)
            threads.shutdownNow()
        }
    }

    private fun open(address: String): PlaybackError? = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput())))
        try {
            withTimeout(60.seconds) { player.open(MediaItem(address)) }
            null
        } catch (failure: PlaybackException) {
            failure.error
        } finally {
            player.closeAndAwait()
        }
    }
}
