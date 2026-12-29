package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.ffmpeg.toRgba
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The black bars of real films (#1649). */
class BlackBarsPlaybackTest {
    private val dir: File = kotlin.io.path.createTempDirectory("bars").toFile().also { it.deleteOnExit() }

    @AfterTest
    fun deleteFilms() { dir.deleteRecursively() }

    /** A film of 640 by 360 that [graph] draws. */
    private fun film(name: String, graph: String, vararg more: String): File {
        val file = File(dir, name)
        val run = runCatching {
            ProcessBuilder(
                listOf("ffmpeg", "-v", "error", "-y", "-filter_complex", graph, "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p") + more + file.path,
            ).redirectErrorStream(true).start()
        }.getOrNull()
        requireTestMedia(run != null, "no ffmpeg on PATH")
        val said = run!!.inputStream.bufferedReader().readText()
        assertEquals(0, run.waitFor(), said)
        return file
    }

    private fun picture(width: Int, height: Int, seconds: Int) =
        "testsrc2=s=${width}x$height:r=25:d=$seconds,pad=640:360:(ow-iw)/2:(oh-ih)/2"

    private fun playing(file: File, check: suspend (KitePlayer) -> Unit): Unit = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
            player.attachRenderer(CapturingScreen())
            player.setCutsBlackBars(true)
            player.open(MediaItem(file.path))
            check(player)
        }
    }

    private fun near(expected: PictureCrop, actual: PictureCrop?) = actual != null &&
        listOf(expected.top - actual.top, expected.bottom - actual.bottom, expected.left - actual.left, expected.right - actual.right).all { abs(it) <= 2 }

    private suspend fun KitePlayer.cuts(expected: PictureCrop) {
        val found = runCatching { withTimeout(12.seconds) { state.first { near(expected, it.cutEdges) } } }.getOrNull()
        assertNotNull(found, "expected $expected, was ${state.value.cutEdges} at ${progress.value.position}")
    }

    @Test
    fun barsAboveAndBelowAreCutFromTheScreenshotToo() = playing(film("wide.mp4", picture(640, 272, 6))) { player ->
        player.play()
        player.cuts(PictureCrop(top = 44, bottom = 44))
        assertEquals(640f / 272, assertNotNull(player.state.value.shownAspect), 0.05f)
        player.pause()
        val shot = player.captureFrame().use { it.toRgba() }
        assertEquals(640, shot.width)
        assertTrue(abs(shot.height - 272) <= 4, "the screenshot has ${shot.height} rows")
        player.setCutsBlackBars(false)
        withTimeout(10.seconds) { player.state.first { it.cutEdges == null } }
        assertEquals(360, player.captureFrame().use { it.toRgba() }.height)
    }

    @Test
    fun barsAtTheSidesAndAtAllSidesAreCut() {
        playing(film("old.mp4", picture(480, 360, 6))) { player ->
            player.play()
            player.cuts(PictureCrop(left = 80, right = 80))
        }
        playing(film("window.mp4", picture(480, 272, 9))) { player ->
            player.play()
            player.cuts(PictureCrop(top = 44, bottom = 44, left = 80, right = 80))
        }
    }

    /** The bars of the stored picture stand at its left and right, and the viewer sees them above and below. */
    @Test
    fun aTurnedFilmIsCutWhereItIsStored() {
        val flat = film("flat.mp4", picture(480, 360, 6))
        val turned = File(dir, "turned.mp4")
        val run = ProcessBuilder("ffmpeg", "-v", "error", "-y", "-display_rotation", "90", "-i", flat.path, "-c", "copy", turned.path)
            .redirectErrorStream(true).start()
        val said = run.inputStream.bufferedReader().readText()
        requireTestMedia(run.waitFor() == 0, "this ffmpeg cannot turn a film: $said")
        playing(turned) { player ->
            player.play()
            player.cuts(PictureCrop(left = 80, right = 80))
            assertEquals(360f / 480, assertNotNull(player.state.value.shownAspect), 0.02f)
        }
    }

    @Test
    fun aNightSceneIsNotCut() {
        val night = "color=black:s=640x360:r=25:d=4,drawbox=x=300:y=150:w=60:h=40:color=orange:t=fill," +
            "drawbox=x=120:y=200:w=8:h=8:color=white:t=fill,noise=alls=6:allf=t"
        playing(film("night.mp4", night)) { player ->
            player.play()
            withTimeout(20.seconds) {
                while (player.state.value.status != PlaybackStatus.Ended) {
                    assertNull(player.state.value.cutEdges)
                    delay(20.milliseconds)
                }
            }
        }
    }

    @Test
    fun aFilmThatChangesItsShapeIsFollowedWithinASecond() {
        val graph = "${picture(640, 272, 4)}[a];testsrc2=s=640x360:r=25:d=3[b];${picture(640, 272, 4)}[c];[a][b][c]concat=n=3"
        playing(film("shapes.mp4", graph)) { player ->
            player.play()
            player.cuts(PictureCrop(top = 44, bottom = 44))
            withTimeout(12.seconds) { player.state.first { it.cutEdges == null } }
            val back = player.progress.value.position
            // The published position is up to a quarter of a second behind the picture.
            assertTrue(back in 3600.milliseconds..4900.milliseconds, "the whole picture came back at $back")
            player.cuts(PictureCrop(top = 44, bottom = 44))
            val again = player.progress.value.position
            assertTrue(again in 7000.milliseconds..8300.milliseconds, "the bars went at $again")
        }
    }

    @Test
    fun thePictureOfAnAppsOwnCutShowsWhilePaused() = playing(film("own.mp4", picture(640, 272, 3))) { player ->
        player.setPictureCrop(PictureCrop(top = 20, left = 10))
        player.cuts(PictureCrop(top = 20, left = 10))
        val shot = player.captureFrame().use { it.toRgba() }
        assertEquals(630 to 340, shot.width to shot.height)
        // More than the picture has: it shows whole.
        player.setPictureCrop(PictureCrop(top = 400))
        withTimeout(10.seconds) { player.state.first { it.cutEdges == null } }
        assertEquals(PictureCrop(top = 400), player.state.value.pictureCrop)
        assertEquals(360, player.captureFrame().use { it.toRgba() }.height)
    }
}
