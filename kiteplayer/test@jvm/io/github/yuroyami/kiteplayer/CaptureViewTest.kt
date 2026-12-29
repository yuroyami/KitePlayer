package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.SnapshotFormat
import io.github.yuroyami.kiteplayer.ffmpeg.encodeImage
import io.github.yuroyami.kiteplayer.ffmpeg.toRgba
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Stills of what the screen shows, from a real player (#1658). */
class CaptureViewTest {
    private fun media(name: String): File {
        val file = listOf("../testmedia", "testmedia", System.getenv("KITEPLAYER_TESTMEDIA") ?: ".").map { File(it, name) }.firstOrNull { it.isFile }
        requireTestMedia(file != null, "no $name")
        return file!!
    }

    private fun opened(name: String, block: suspend (KitePlayer) -> Unit) = opened(media(name), block)

    private fun opened(file: File, block: suspend (KitePlayer) -> Unit) = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()), hardwareDecode = HwdecPolicy.Off)).use { player ->
            player.attachRenderer(CapturingScreen())
            player.open(MediaItem(file.path))
            withTimeout(30.seconds) { block(player) }
        }
    }

    private fun RgbaBitmap.at(x: Int, y: Int): Int {
        val from = (y * width + x) * 4
        return (0 until 3).fold(0) { colour, channel -> (colour shl 8) or (pixels[from + channel].toInt() and 0xFF) }
    }

    private fun assertColour(expected: Int, actual: Int, where: String) =
        assertTrue((0..16 step 8).all { abs((expected shr it and 0xFF) - (actual shr it and 0xFF)) <= 24 }, "$where: expected ${expected.toString(16)}, was ${actual.toString(16)}")

    /** The colour of a view's left edge, middle and right edge, halfway down. */
    private suspend fun KitePlayer.across(view: SphericalView): List<Int> {
        setSphericalView(view)
        val picture = captureView(400, 300).use { it.toRgba() }
        assertEquals(400 to 300, picture.width to picture.height)
        return listOf(picture.at(2, 150), picture.at(200, 150), picture.at(397, 150))
    }

    /** The view spans 48 degrees to each side, so an edge shows the band beside the middle's. */
    private suspend fun KitePlayer.showsTheBands() {
        val flat = captureFrame().use { it.toRgba() }
        // The colour of the band that is centred on this longitude, from the player's own flat picture.
        fun band(degrees: Int) = flat.at(((degrees + 180) * flat.width / 360 + 4) % flat.width, flat.height / 2)
        for ((yaw, bands) in listOf(0 to listOf(-45, 0, 45), 90 to listOf(45, 90, 135), 180 to listOf(135, 180, -135))) {
            val seen = across(SphericalView(yaw = yaw.toFloat()))
            for (place in 0 until 3) assertColour(band(bands[place]), seen[place], "yaw $yaw, place $place")
        }
        assertColour(flat.at(flat.width / 2, 2), across(SphericalView(pitch = 90f))[1], "straight up")
    }

    @Test
    fun aPausedPlayerGivesTheViewIntoTheSphere() = opened("spherical/equirect.mkv") { player ->
        player.showsTheBands()
        val captured = player.captureView(40, 30)
        assertEquals(ProjectionKind.Equirectangular, captured.view?.projection?.kind)
        assertNull(player.captureFrame().view)
        assertTrue(captured.encodeImage(SnapshotFormat.Png).size > 100)
        // The flat picture is fitted into the size, with its bars.
        player.setSphericalView(SphericalView(projected = false))
        val flat = player.captureView(512, 300).use { it.toRgba() }
        assertColour(0, flat.at(256, 5), "the bar above")
        assertColour(player.captureFrame().use { it.toRgba() }.at(256, 128), flat.at(256, 150), "the middle")
    }

    @Test
    fun aPlayingPlayerGivesTheViewToo() = opened("spherical/equirect.mkv") { player ->
        player.play()
        player.showsTheBands()
    }

    @Test
    fun aFlatPictureAtItsOwnSizeIsTheSameAsOnTheScreen() {
        for (name in listOf("colors-pq.mp4", "colors-bt709.mp4", "rotated90ccw.mp4", "mirrored.mp4")) opened(name) { player ->
            for (turn in listOf(VideoTransform.Identity, VideoTransform(rotationDegrees = 90, mirrorHorizontal = true))) {
                player.setVideoTransform(turn)
                val whole = player.captureFrame().use { it.toRgba() }
                val view = player.captureView(whole.width, whole.height).use { it.toRgba() }
                val far = whole.pixels.indices.maxOf { abs((whole.pixels[it].toInt() and 0xFF) - (view.pixels[it].toInt() and 0xFF)) }
                assertTrue(far <= 1, "$name with $turn differs by $far")
            }
        }
    }

    @Test
    fun theZoomThePanAndThePictureControlsAreInTheStill() = opened("colors-bt709.mp4") { player ->
        val whole = player.captureFrame().use { it.toRgba() }
        player.setVideoTransform(VideoTransform(zoom = 2f, panX = 0.25f, panY = 0.25f))
        val near = player.captureView(whole.width, whole.height).use { it.toRgba() }
        for ((x, y) in listOf(0.1 to 0.1, 0.3 to 0.7, 0.8 to 0.2)) {
            val at = (x * whole.width).toInt() to (y * whole.height).toInt()
            // Half a pixel of the film lies between two of the still, so it is one of the film's neighbours or a blend of them.
            val around = (-1..1).flatMap { dy -> (-1..1).map { dx -> whole.at(at.first / 2 + dx, at.second / 2 + dy) } }
            for (shift in 0..16 step 8) {
                val levels = around.map { it shr shift and 0xFF }
                assertTrue((near.at(at.first, at.second) shr shift and 0xFF) in levels.min() - 1..levels.max() + 1, "the top left quarter at $at")
            }
        }
        player.setVideoTransform(VideoTransform.Identity)
        player.setVideoAdjustments(VideoAdjustments(saturation = 0f, gamma = 1.5f))
        val grey = player.captureView(whole.width, whole.height).use { it.toRgba() }
        val spread = grey.pixels.indices.step(4).maxOf { abs((grey.pixels[it].toInt() and 0xFF) - (grey.pixels[it + 2].toInt() and 0xFF)) }
        assertTrue(spread <= 1, "a colour is left: $spread")
        val _ = assertFailsWith<IllegalArgumentException> { player.captureView(0, 100) }
        val _ = assertFailsWith<IllegalArgumentException> { player.captureView(100_000, 100_000) }
    }

    /** The bars of a wide view stay below the picture, and a line of text is laid out for the view and not for the film. */
    @Test
    fun theSubtitlesAreLaidOutForTheView() {
        val folder = kotlin.io.path.createTempDirectory("still").toFile()
        try {
            val film = File(folder, "film.mkv")
            File(folder, "film.srt").writeText("1\n00:00:00,000 --> 00:00:05,000\nHello there\n")
            val run = runCatching {
                ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "color=blue:s=320x180:r=25:d=3", "-i", "film.srt", "-c:v", "ffv1", "-c:s", "srt", film.path)
                    .directory(folder).redirectErrorStream(true).start()
            }.getOrNull()
            requireTestMedia(run != null, "no ffmpeg on PATH")
            val said = run!!.inputStream.bufferedReader().readText()
            assertEquals(0, run.waitFor(), said)
            opened(film) { player ->
                val track = player.state.value.tracks.all.first { it.kind == TrackKind.Subtitle }
                player.selectTrack(TrackKind.Subtitle, track.id)
                player.seek(1.seconds)
                val view = player.captureView(640, 480, withSubtitles = true)
                // A build with nothing to draw text with has no overlay, on both calls.
                val overlay = view.overlay
                assertEquals(player.captureFrame(withSubtitles = true).overlay == null, overlay == null)
                if (overlay != null) assertEquals(640 to 480, overlay.viewportWidth to overlay.viewportHeight)
            }
        } finally {
            val _ = folder.deleteRecursively()
        }
    }
}
