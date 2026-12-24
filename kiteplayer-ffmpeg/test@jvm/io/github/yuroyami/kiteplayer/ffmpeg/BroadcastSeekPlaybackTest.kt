package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The whole player seeking in a recorded transport stream (#1795). */
class BroadcastSeekPlaybackTest {

    @Test
    fun aSeekToTheStartShowsTheStart() = playing("ts-gop10.ts") { player, screen ->
        assertTrue(waitUntil { player.position() > 1.seconds }, "it plays: ${player.position()}")
        screen.shownPts.clear()
        player.seek(Duration.ZERO)
        val since = TimeSource.Monotonic.markNow()
        val positions = mutableListOf<Duration>()
        while (since.elapsedNow() < 900.milliseconds) {
            positions += player.position()
            delay(10)
        }
        val shown = assertNotNull(screen.shownPts.firstOrNull(), "a picture came after the seek")
        assertTrue(shown <= 100_000, "the first picture after a seek to the start is that of $shown us")
        assertTrue(positions.max() <= 1.seconds, "the position went up to ${positions.max()}")
    }

    /** With no keyframe to decode from, the hardware decoder of macOS failed. */
    @Test
    fun aSeekInAFileOfOneKeyframeKeepsItsDecoder() = playing("ts-one-key.ts") { player, screen ->
        screen.shownPts.clear()
        player.seek(1.seconds)
        assertTrue(waitUntil { screen.shownPts.isNotEmpty() }, "no picture came after the seek")
        assertTrue(screen.shownPts.first() in 960_000..1_100_000, "it shows ${screen.shownPts.first()} us")
        assertTrue(waitUntil { player.position() > 2.seconds }, "it plays on: ${player.position()}")
        assertEquals(emptyList(), player.warningHistory().filterIsInstance<PlaybackWarning.HardwareDecodeUnavailable>())
    }

    private fun playing(clip: String, block: suspend (KitePlayer, FlashRecorder) -> Unit) = runBlocking {
        val file = File(formatMatrixMediaDir() ?: error("no testmedia directory"), clip)
        requireTestMedia(file.isFile, "testmedia is missing $clip; run scripts/testmedia.sh")
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val screen = FlashRecorder()
            player.attachRendererAndAwait(screen)
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            player.play()
            block(player, screen)
        } finally {
            player.closeAndAwait()
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean): Boolean {
        val since = TimeSource.Monotonic.markNow()
        while (!condition()) {
            if (since.elapsedNow() > 10.seconds) return false
            delay(10)
        }
        return true
    }
}
