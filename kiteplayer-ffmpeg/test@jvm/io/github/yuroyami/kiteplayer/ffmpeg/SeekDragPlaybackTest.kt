package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A drag of the seek bar over a real 1080p film shows pictures in every seek mode (#1854). */
class SeekDragPlaybackTest {

    @Test
    fun aDragOverA1080pFilmShowsPictures() = runBlocking {
        val file = File(formatMatrixMediaDir(), "sync1080p30.mp4")
        requireTestMedia(file.exists(), "$file is missing; run scripts/testmedia.sh")
        val slow = mutableListOf<String>()
        for (mode in SeekMode.entries) {
            val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
            try {
                val screen = FlashRecorder()
                player.attachRendererAndAwait(screen)
                withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
                delay(300.milliseconds)
                val before = screen.shownPts.size
                val began = TimeSource.Monotonic.markNow()
                while (began.elapsedNow() < 4.seconds) {
                    player.requestSeek(1.seconds + began.elapsedNow() * 2, mode)
                    delay(16.milliseconds)
                }
                val perSecond = (screen.shownPts.size - before) / 4.0
                println("a drag with $mode showed $perSecond pictures a second")
                if (perSecond < 10) slow += "$mode: $perSecond pictures a second"
            } finally {
                player.closeAndAwait()
            }
        }
        assertEquals(emptyList(), slow)
    }
}
