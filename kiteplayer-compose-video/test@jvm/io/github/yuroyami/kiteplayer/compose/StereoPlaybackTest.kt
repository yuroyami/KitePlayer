package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.Stereo3dMode
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The whole player drawing a stereo 3D video through the Compose canvas path (#697), on the clips
 * `scripts/testmedia.sh` makes in `testmedia/stereo`. Each eye there is one flat colour with a mark:
 * the left eye red with a white mark over its left quarter, the right eye blue with a yellow mark
 * over its right quarter. The picture is drawn into 200 by 100, a 2:1 box that a 2:1 eye fills,
 * and read along its middle row at 12, 62, 137 and 187 pixels from the left: inside an eye's mark
 * when one eye fills the box, and inside the whole picture's marks when both are drawn.
 */
class StereoPlaybackTest {
    init { useSkiaGraphics() }

    private fun fixture(name: String): File {
        val dir = System.getenv("KITEPLAYER_TESTMEDIA") ?: error("no testmedia directory")
        return File(dir, name).takeIf { it.isFile } ?: error("testmedia is missing $name; run scripts/testmedia.sh")
    }

    /** The clips have no sound, so nothing ever asks for a sink. */
    private object Silence : OutputBackend {
        override val clock: MonotonicClock = MonotonicClock.System
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String = "none"
            override suspend fun create(): AudioSink = error("a clip with no sound asked for a sink")
        }
    }

    private fun player() = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), Silence)))

    /** The pixels at [xs] along the middle row of the picture [state] holds, drawn as KiteVideo draws it. */
    private fun row(state: KiteVideoState, xs: List<Int>, width: Int, height: Int): List<Int> {
        val frame = state.acquireFrameForDraw() ?: error("no picture was published")
        try {
            val target = ImageBitmap(width, height)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(target), Size(width.toFloat(), height.toFloat())) {
                drawFramePicture(frame, VideoScale.Fit, VideoTransform.Identity, FilterQuality.Low, null, state.sphere.value, state.anaglyph.value)
            }
            val pixels = IntArray(width * height)
            target.readPixels(pixels)
            return xs.map { pixels[(height / 2) * width + it] }
        } finally {
            state.frameDrawFinished(frame, recorded = false)
        }
    }

    /** True when [argb] is [rgb] within the rounding of the picture's encoding. */
    private fun near(argb: Int, rgb: Int): Boolean = (0..2).all { channel ->
        abs((argb shr (8 * channel) and 0xFF) - (rgb shr (8 * channel) and 0xFF)) <= 24
    }

    private suspend fun awaitRow(
        state: KiteVideoState,
        expected: List<Int>,
        what: String,
        xs: List<Int> = QUARTERS,
        width: Int = 200,
        height: Int = 100,
    ) {
        var last = emptyList<Int>()
        try {
            withTimeout(10.seconds) {
                while (true) {
                    if (state.frame.value != null) {
                        last = row(state, xs, width, height)
                        if (last.zip(expected).all { (argb, rgb) -> near(argb, rgb) }) return@withTimeout
                    }
                    delay(20.milliseconds)
                }
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            val seen = last.joinToString { Integer.toHexString(it and 0xFFFFFF) }
            val wanted = expected.joinToString { Integer.toHexString(it) }
            throw AssertionError("$what: the row read $seen, not $wanted", timeout)
        }
    }

    private suspend fun KitePlayer.openWith(state: KiteVideoState, name: String) {
        attachRendererAndAwait(state.renderer)
        withTimeout(30.seconds) { open(MediaItem(fixture(name).absolutePath)) }
    }

    @Test
    fun aSideBySideClipShowsTheLeftEyeStretchedBackToItsShape() = runBlocking {
        val state = KiteVideoState()
        val player = player()
        try {
            player.openWith(state, "stereo/sbs-half.mkv")
            // One eye fills the 2:1 box: the white mark is its left quarter and red the rest.
            awaitRow(state, listOf(WHITE, RED, RED, RED), "the left eye by default")
            // The track reports what the file holds and the player what it shows: one 128 by 128
            // view, stretched back to 2:1.
            assertEquals(VideoSize(256, 128), player.state.value.tracks.all.single { it.kind == TrackKind.Video }.videoSize)
            val shown = assertNotNull(player.state.value.videoSize)
            assertEquals(listOf(128, 128), listOf(shown.width, shown.height))
            assertEquals(256, shown.displayWidth)
        } finally {
            player.closeAndAwait()
            state.renderer.close()
        }
    }

    @Test
    fun eachModeShowsWhatItNames() = runBlocking {
        val state = KiteVideoState()
        val player = player()
        try {
            player.openWith(state, "stereo/sbs-half.mkv")
            awaitRow(state, listOf(WHITE, RED, RED, RED), "the left eye by default")
            player.setStereo3dMode(Stereo3dMode.RightEye)
            awaitRow(state, listOf(BLUE, BLUE, BLUE, YELLOW), "the right eye")
            player.setStereo3dMode(Stereo3dMode.AsStored)
            awaitRow(state, listOf(WHITE, RED, BLUE, YELLOW), "both eyes as stored")
            player.setStereo3dMode(Stereo3dMode.LeftEye)
            awaitRow(state, listOf(WHITE, RED, RED, RED), "the left eye again")
            assertEquals(Stereo3dMode.LeftEye, player.state.value.stereo3dMode)
        } finally {
            player.closeAndAwait()
            state.renderer.close()
        }
    }

    @Test
    fun theAnaglyphIsFFmpegsRedAndCyanDubois() = runBlocking {
        // FFmpeg's stereo3d=sbsl:arcd of the clip's first picture, one eye's 128 by 128 in RGB bytes.
        val oracle = fixture("stereo/sbs-half-arcd.rgb").readBytes()
        assertEquals(128 * 128 * 3, oracle.size)
        val expected = QUARTERS.map { x ->
            val at = (64 * 128 + x * 128 / 200) * 3
            (oracle[at].toInt() and 0xFF shl 16) or (oracle[at + 1].toInt() and 0xFF shl 8) or (oracle[at + 2].toInt() and 0xFF)
        }
        // Neither eye's colours, so the test cannot pass on one eye drawn alone.
        for (eye in listOf(listOf(WHITE, RED, RED, RED), listOf(BLUE, BLUE, BLUE, YELLOW))) {
            assertTrue(expected.zip(eye).any { (a, b) -> !near(a, b) }, "the anaglyph reads as one eye")
        }
        val state = KiteVideoState()
        val player = player()
        try {
            assertTrue(state.renderer.drawsAnaglyph, "the desktop draws an anaglyph")
            player.setStereo3dMode(Stereo3dMode.Anaglyph)
            player.openWith(state, "stereo/sbs-half.mkv")
            awaitRow(state, expected, "the anaglyph, against FFmpeg's")
            player.setStereo3dMode(Stereo3dMode.PrimaryEye)
            awaitRow(state, listOf(WHITE, RED, RED, RED), "the left eye after the anaglyph")
            player.setStereo3dMode(Stereo3dMode.Anaglyph)
            awaitRow(state, expected, "the anaglyph again")
            assertTrue(
                player.warningHistory().none { it.warning is PlaybackWarning.Stereo3dModeUnavailable },
                "a renderer that draws the anaglyph warns nothing",
            )
        } finally {
            player.closeAndAwait()
            state.renderer.close()
        }
    }

    @Test
    fun aFullWidthPairAndAnUntaggedClipKeepTheirShape() = runBlocking {
        val state = KiteVideoState()
        val player = player()
        try {
            // Each view of sbs-full.mkv is 256 by 128 at its own size, so the eye alone fills the box.
            player.openWith(state, "stereo/sbs-full.mkv")
            awaitRow(state, listOf(WHITE, RED, RED, RED), "the left eye of a full width pair")
            player.stop()
            // With no StereoMode the picture is drawn whole, as before.
            withTimeout(30.seconds) { player.open(MediaItem(fixture("stereo/sbs-untagged.mkv").absolutePath)) }
            awaitRow(state, listOf(WHITE, RED, BLUE, YELLOW), "an untagged clip")
        } finally {
            player.closeAndAwait()
            state.renderer.close()
        }
    }

    @Test
    fun aTopBottom360ClipMapsOneEyeOntoTheSphere() = runBlocking {
        val state = KiteVideoState()
        val player = player()
        try {
            // Each eye is a whole sphere of the bands in testmedia/spherical, the right one negated.
            // Mapped whole, the sphere would wrap both eyes and the centre would fall between them.
            player.openWith(state, "stereo/tb-360.mp4")
            awaitRow(state, listOf(RED), "the left eye's front", xs = listOf(80), width = 160, height = 90)
            player.setStereo3dMode(Stereo3dMode.RightEye)
            awaitRow(state, listOf(CYAN), "the right eye's front", xs = listOf(80), width = 160, height = 90)
        } finally {
            player.closeAndAwait()
            state.renderer.close()
        }
    }

    private companion object {
        val QUARTERS = listOf(12, 62, 137, 187)
        const val WHITE = 0xFFFFFF
        const val RED = 0xFF0000
        const val BLUE = 0x0000FF
        const val YELLOW = 0xFFFF00
        const val CYAN = 0x00FFFF
    }
}
