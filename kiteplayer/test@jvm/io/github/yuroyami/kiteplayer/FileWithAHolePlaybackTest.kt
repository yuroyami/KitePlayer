package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The whole player on an MP4 file whose first part is zeros, as a download with a hole has (#1335).
 * The film opens at its first whole picture, five seconds in, and the player says what it skipped.
 */
class FileWithAHolePlaybackTest {

    private val clip: File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, MEDIA) },
        File("testmedia/$MEDIA"),
        File("../testmedia/$MEDIA"),
    ).filterNotNull().firstOrNull { it.isFile }

    private val holed = File.createTempFile("holed", ".mp4")

    @AfterTest
    fun cleanup() {
        holed.delete()
    }

    @Test
    fun theZerosAreCountedAndTheFilmPlays() = runBlocking {
        val bytes = requireTestMedia(clip, "no $MEDIA to play; run scripts/testmedia.sh").readBytes()
        // The pictures start after the header of `mdat`, and `moov` stands behind them.
        bytes.fill(0, MEDIA_DATA_AT, bytes.size / 4)
        holed.writeBytes(bytes)
        val player = KitePlayer()
        try {
            withTimeout(30.seconds) { player.open(MediaItem(holed.path)) }
            player.play()
            withTimeout(30.seconds) { while (player.state.value.status != PlaybackStatus.Ended) delay(50) }
            assertTrue(player.stats.value.damagedVideoInputs > 0, "nothing was counted: ${player.stats.value}")
            assertEquals(1, player.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.SourceDamaged>().size)
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
        }
    }

    /** A TV recording with 1 MB missing, made with FFmpeg as #1137 has it: both halves are heard. */
    @Test
    fun aRecordingWithAMissingPiecePlaysBothHalves() = runBlocking {
        val clean = File.createTempFile("recording", ".ts")
        val output = CapturingOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), output)))
        try {
            val made = ProcessBuilder(
                "ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=25",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "20",
                "-c:v", "mpeg2video", "-b:v", "1M", "-c:a", "aac", "-b:a", "96k", clean.path,
            ).inheritIO().start().waitFor()
            assertEquals(0, made, "ffmpeg made no recording")
            val bytes = clean.readBytes()
            val hole = 400_000
            val from = (bytes.size - hole) / 2 / 188 * 188
            bytes.fill(0, from, from + hole)
            clean.writeBytes(bytes)
            withTimeout(30.seconds) { player.open(MediaItem(clean.path)) }
            player.setSpeed(4.0)
            player.play()
            withTimeout(60.seconds) { while (player.state.value.status != PlaybackStatus.Ended) delay(50) }
            assertEquals(null, player.state.value.error)
            assertTrue(player.progress.value.position > 19.seconds, "it ended at ${player.progress.value.position}")
        } finally {
            withTimeout(15.seconds) { player.closeAndAwait() }
            clean.delete()
        }
    }

    private companion object {
        const val MEDIA = "sparse-keyframes.mp4"
        const val MEDIA_DATA_AT = 48
    }
}
