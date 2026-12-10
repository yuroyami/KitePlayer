package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An `nfs://` item through the whole player, found by discovery like any app would find it (#1011):
 * it plays, seeks back and forward, and plays to its end. An export that takes only privileged
 * ports fails the open with a typed error that names the `insecure` option.
 */
class NfsPlaybackTest {

    private val clip = File(testMediaDirectory(), "multitrack.mkv")

    @Test
    fun anNfsItemPlaysSeeksBackAndForwardAndEnds() = withPlayer { server, player, renderer ->
        withTimeout(30.seconds) { player.open(MediaItem(server.address(clip.name))) }
        val duration = player.state.value.duration
        assertTrue(duration != null && duration > 5.seconds, "the duration is $duration")
        player.play()
        assertTrue(waitFor(15.seconds) { player.position() > 2.seconds }, "it did not play: ${player.state.value.status} at ${player.position()}")

        player.seek(500.milliseconds, SeekMode.Precise)
        assertTrue(player.position() < 1500.milliseconds, "the seek back landed at ${player.position()}")
        assertTrue(waitFor(10.seconds) { player.position() > 1500.milliseconds }, "it did not play on after the seek back: ${player.position()}")

        val framesBefore = renderer.frames.get()
        player.seek(duration!! - 1500.milliseconds, SeekMode.Precise)
        assertTrue(player.position() >= duration - 1600.milliseconds, "the seek forward landed at ${player.position()}")
        assertTrue(
            waitFor(15.seconds) { player.state.value.status == PlaybackStatus.Ended },
            "it did not end: ${player.state.value.status} at ${player.position()}",
        )
        assertTrue(renderer.frames.get() > framesBefore, "no picture after the seek forward")
    }

    @Test
    fun aSecureExportFailsTheOpenAndSaysWhy() = withPlayer { server, player, _ ->
        val failure = assertFailsWith<PlaybackException> {
            withTimeout(20.seconds) { player.open(MediaItem(server.secureAddress())) }
        }
        val error = assertIs<PlaybackError.SourceUnavailable>(failure.error)
        assertTrue("insecure" in error.message, error.message)
    }

    private fun withPlayer(block: suspend (NfsServer, KitePlayer, CountingRenderer) -> Unit) = runBlocking {
        if (!NfsServer.runsHere("NfsPlaybackTest")) return@runBlocking
        check(clip.isFile) { "no ${clip.name}; run scripts/testmedia.sh" }
        val player = KitePlayer.create(
            PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), HeadlessOutput()), progressInterval = 50.milliseconds),
        )
        try {
            val renderer = CountingRenderer()
            player.attachRendererAndAwait(renderer)
            block(NfsServer.shared, player, renderer)
        } finally {
            player.closeAndAwait()
        }
    }

    private suspend fun waitFor(limit: Duration, condition: () -> Boolean): Boolean =
        withTimeoutOrNull(limit) {
            while (!condition()) delay(20.milliseconds)
            true
        } ?: false
}
