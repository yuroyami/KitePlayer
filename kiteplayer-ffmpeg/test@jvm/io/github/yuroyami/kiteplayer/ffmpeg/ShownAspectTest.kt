package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The track carries the turn and the mirror of the container's display matrix, and the snapshot
 * the shape of the picture as shown (#936). `rotated90ccw.mp4` stores a 320x240 picture and turns
 * it a quarter counterclockwise, which is 270 clockwise, so it shows 240 wide and 320 high.
 * `mirrored.mp4` stores the same picture mirrored.
 */
class ShownAspectTest {

    @Test
    fun aTurnedPictureShowsPortrait() {
        val state = opened("rotated90ccw.mp4")
        val video = assertNotNull(state.tracks.selectedTrack(TrackKind.Video))
        assertEquals(270, video.rotationDegrees, "the track says the file's turn, clockwise")
        assertFalse(video.mirrored)
        assertEquals(240f / 320f, assertNotNull(state.shownAspect), 1e-4f, "the picture shows portrait")
    }

    @Test
    fun aMirroredPictureKeepsItsShape() {
        val state = opened("mirrored.mp4")
        val video = assertNotNull(state.tracks.selectedTrack(TrackKind.Video))
        assertTrue(video.mirrored, "the track says the file's mirror")
        assertEquals(0, video.rotationDegrees)
        assertEquals(320f / 240f, assertNotNull(state.shownAspect), 1e-4f, "a mirror does not turn the picture")
    }

    private fun opened(name: String): PlayerSnapshot = runBlocking {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        val file = File(dir, name).takeIf { it.isFile } ?: error("testmedia is missing $name; run scripts/testmedia.sh")
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            player.state.value
        } finally {
            player.closeAndAwait()
        }
    }
}
