package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.CapturingOutput
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ObservedBackend
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A song with embedded cover art selects the cover as its video track. The background policy must
 * not park that cover as a picture: turning it off and on around a trip away stopped the sound on
 * Android (#1023).
 */
class CoverArtBackgroundTest {

    private val song: File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, MEDIA) },
        File("testmedia/$MEDIA"),
        File("../testmedia/$MEDIA"),
    ).filterNotNull().firstOrNull { it.isFile }

    /** Records each video switch the background applier asks of a real player's session target. */
    private class Recording(private val real: SessionTarget) : SessionTarget by real {
        val calls = mutableListOf<String>()
        override fun setVideoEnabled(enabled: Boolean) {
            calls += "video $enabled"
            real.setVideoEnabled(enabled)
        }
    }

    @Test
    fun aTripAwayLeavesTheVideoSwitchOfASongWithCoverArtAlone() = runBlocking {
        val file = requireTestMedia(song, "no $MEDIA to play; run scripts/testmedia.sh")
        val output = CapturingOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output)))
        try {
            withTimeout(15.seconds) { player.open(MediaItem(file.absolutePath)) }
            player.play()
            awaitPosition(player, 300)
            val cover = player.state.value.tracks.selectedTrack(TrackKind.Video)
            assertTrue(cover?.isCoverArt == true, "the cover was not the selected video track: $cover")

            val target = Recording(PlayerSessionTarget(player))
            assertEquals(false, target.hasPicture, "cover art counted as a picture to park")
            val applier = BackgroundApplier(target, BackgroundPolicy.ContinueAudio)
            applier.handle(foreground = false)
            applier.handle(foreground = true)
            assertEquals(emptyList(), target.calls, "a trip away switched the video of a song with cover art")
            assertTrue(player.state.value.videoEnabled, "the video switch was left off")
        } finally {
            withContext(NonCancellable) { withTimeout(10.seconds) { player.closeAndAwait() } }
            output.close()
        }
    }

    private suspend fun awaitPosition(player: KitePlayer, millis: Long) {
        val reached = withTimeoutOrNull(20.seconds) {
            while (player.progress.value.position.inWholeMilliseconds < millis) delay(20.milliseconds)
            true
        }
        assertTrue(reached == true, "the song never reached $millis ms: ${player.progress.value}")
    }

    private companion object {
        const val MEDIA = "audio-cover.mp3"
    }
}
