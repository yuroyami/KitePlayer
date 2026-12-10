package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.Stereo3dArrangement
import io.github.yuroyami.kiteplayer.Stereo3dLayout
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A stereo 3D video's layout, as the FFmpeg backend reports it and the player lists it (#697), on
 * the fixtures `scripts/testmedia.sh` makes in `testmedia/stereo`.
 */
class StereoVideoTest {

    private fun fixture(name: String): File {
        val dir = formatMatrixMediaDir() ?: error("no testmedia directory")
        return File(dir, name).takeIf { it.isFile }
            ?: error("testmedia is missing $name; run scripts/testmedia.sh")
    }

    private suspend fun videoOf(name: String): PlayerStreamInfo =
        KiteFFmpegMediaBackend().open(MediaItem(fixture(name).absolutePath)).use { session ->
            session.source.streams.single { it.kind == TrackKind.Video }
        }

    @Test
    fun theBackendReadsMatroskaStereoMode() = runBlocking {
        assertEquals(Stereo3dLayout(Stereo3dArrangement.SideBySide), videoOf("stereo/sbs-half.mkv").stereo3d)
        assertEquals(Stereo3dLayout(Stereo3dArrangement.SideBySide), videoOf("stereo/sbs-full.mkv").stereo3d)
    }

    @Test
    fun theBackendReadsAnMp4StereoBoxBesideTheProjection() = runBlocking {
        val video = videoOf("stereo/tb-360.mp4")
        assertEquals(Stereo3dLayout(Stereo3dArrangement.TopBottom), video.stereo3d)
        assertEquals(VideoProjection(ProjectionKind.Equirectangular), video.projection)
    }

    @Test
    fun aClipWithNoTagReportsNoLayout() = runBlocking {
        assertEquals(null, videoOf("stereo/sbs-untagged.mkv").stereo3d, "the same pictures with no StereoMode")
        assertEquals(null, videoOf("spherical/equirect.mkv").stereo3d, "a 360 degree clip with one view")
        assertEquals(null, videoOf("sync1080p30.mp4").stereo3d, "an MP4 file with no stereo box")
    }

    @Test
    fun theVideoTrackListsTheLayout() = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem(fixture("stereo/tb-360.mp4").absolutePath)) }
            val track = player.state.value.tracks.selectedTrack(TrackKind.Video)
            assertEquals(Stereo3dLayout(Stereo3dArrangement.TopBottom), track?.stereo3d)
            assertEquals(VideoProjection(ProjectionKind.Equirectangular), track?.projection)
        } finally {
            player.closeAndAwait()
        }
    }
}
