package io.github.yuroyami.kiteplayer.smb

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
import io.github.yuroyami.kiteplayer.io.addFolderToQueue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An `smb://` item through the whole player, found by discovery like any app would find it (#704):
 * it plays, seeks back and forward, and plays to its end. A wrong password fails the open with a
 * typed error, and nothing the player reports holds the password.
 */
class SmbPlaybackTest {

    private val clip = File(testMediaDirectory(), "multitrack.mkv")

    @Test
    fun anSmbItemPlaysSeeksBackAndForwardAndEnds() = withPlayer { server, player, renderer ->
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
    fun aWrongPasswordFailsTheOpenWithoutShowingIt() = withPlayer { server, player, _ ->
        val wrong = "wrong-Password-77"
        val failure = assertFailsWith<PlaybackException> {
            withTimeout(30.seconds) { player.open(MediaItem(server.address(clip.name, password = wrong))) }
        }
        val error = assertIs<PlaybackError.SourceUnavailable>(failure.error)
        val reported = listOf(
            failure.toString(), failure.stackTraceToString(), error.toString(), error.message, error.uri, error.detail.orEmpty(),
            player.state.value.toString(), player.warningHistory().toString(),
        )
        for (text in reported) assertFalse(wrong in text, "the password is in: $text")
        assertTrue("user name or password" in error.message, error.message)
    }

    @Test
    fun theFilesBesideItOnTheShareFollow() = withPlayer { server, player, _ ->
        // A letter as an escape names the same file as the letter itself.
        withTimeout(30.seconds) { player.open(MediaItem(server.address("mu%6Ctitrack.mkv"))) }
        val added = player.addFolderToQueue(SmbFolder(server.address("")))
        val queue = player.state.value.queue
        assertTrue(added > 5, "$added were added")
        assertEquals(added + 1, queue.size)
        assertEquals(1, queue.count { it.uri.endsWith("titrack.mkv") }, "the open film came twice")
    }

    private fun withPlayer(block: suspend (SambaServer, KitePlayer, CountingRenderer) -> Unit) = runBlocking {
        SambaServer.requireHere("SmbPlaybackTest")
        check(clip.isFile) { "no ${clip.name}; run scripts/testmedia.sh" }
        SambaServer(clip.parentFile).use { server ->
            val player = KitePlayer.create(
                PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), HeadlessOutput()), progressInterval = 50.milliseconds),
            )
            try {
                val renderer = CountingRenderer()
                player.attachRendererAndAwait(renderer)
                block(server, player, renderer)
            } finally {
                player.closeAndAwait()
            }
        }
    }

    private suspend fun waitFor(limit: Duration, condition: () -> Boolean): Boolean =
        withTimeoutOrNull(limit) {
            while (!condition()) delay(20.milliseconds)
            true
        } ?: false
}
