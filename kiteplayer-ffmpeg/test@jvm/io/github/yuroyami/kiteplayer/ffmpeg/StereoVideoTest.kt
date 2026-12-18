package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.ProjectionKind
import io.github.yuroyami.kiteplayer.Stereo3dArrangement
import io.github.yuroyami.kiteplayer.Stereo3dLayout
import io.github.yuroyami.kiteplayer.Stereo3dMode
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoProjection
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume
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
        // The script lists a clip it could not make on this host, such as an MP4 stereo box that an
        // older ffmpeg cannot write, in MANIFEST.txt. Such a test skips with that reason.
        val skipped = File(dir, "MANIFEST.txt").takeIf { it.isFile }?.readLines()
            ?.firstOrNull { it.startsWith("skipped:") && it.substringAfter("skipped:").trim().startsWith("$name:") }
        Assume.assumeTrue(skipped?.substringAfter("$name:")?.trim() ?: "", skipped == null)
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

    @Test
    fun anAnaglyphTheRendererCannotDrawCutsThePrimaryEyeAndSaysSoOnce() = runBlocking {
        val recorder = FirstFrameRecorder()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            player.setStereo3dMode(Stereo3dMode.Anaglyph)
            player.attachRendererAndAwait(recorder)
            withTimeout(30.seconds) { player.open(MediaItem(fixture("stereo/sbs-half.mkv").absolutePath)) }
            val frame = withTimeout(15.seconds) { recorder.first.await() }
            assertEquals(PictureCrop(right = 128), frame.second, "the left eye, the right half cut off")
            assertEquals(VideoSize(256, 128, 2, 1), frame.first, "stretched back to its shape")
            val warnings = player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.Stereo3dModeUnavailable>()
            assertEquals(listOf(Stereo3dMode.Anaglyph), warnings.map { it.mode }, "warned once: $warnings")
        } finally {
            player.closeAndAwait()
        }
    }

    /** Remembers the size and crop of the first frame it is handed, and draws no anaglyph. */
    private class FirstFrameRecorder : VideoRenderer {
        val first = CompletableDeferred<Pair<VideoSize, PictureCrop?>>()

        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

        override fun supports(format: PlayerPixelFormat): Boolean = true

        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
            frame.use { first.complete(it.size to it.crop) }
            return true
        }

        override fun vsyncIntervalNanos(): Long? = null

        override fun setViewport(width: Int, height: Int, scale: Float) = Unit

        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit

        override val events: Flow<RendererEvent> = emptyFlow()

        override val outputSize: VideoSize? get() = null

        override fun close() = Unit
    }
}
