package io.github.yuroyami.kiteplayer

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

    private companion object {
        const val MEDIA = "sparse-keyframes.mp4"
        const val MEDIA_DATA_AT = 48
    }
}
