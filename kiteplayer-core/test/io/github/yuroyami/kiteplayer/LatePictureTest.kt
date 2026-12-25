package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A film whose first picture comes four seconds after its sound (#1830). A place before that picture
 * plays its sound, the position is the place, and the picture joins at its own time.
 */
class LatePictureTest {

    private val firstPicture = 4_000_000L

    private fun late() = MediaScript(
        durationUs = 12_000_000,
        videoTimestampsUs = (firstPicture until 12_000_000L step 40_000L).toList(),
        videoKeyframesUs = (firstPicture until 12_000_000L step 400_000L).toSet(),
        seeksBySoundBeforeThePicture = true,
    )

    /** The media time of every block of sound since the last cut. */
    private class HeardFrom : AudioTap {
        val starts = mutableListOf<Long>()

        override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
            if (interleaved.any { it != 0f }) starts += pts.micros
        }

        override fun onDiscontinuity() = starts.clear()
    }

    /** Plays for [duration] and checks that the position never goes back and that no picture is early. */
    private suspend fun CoreHarness.playsOnFrom(player: KitePlayer, from: Duration, duration: Duration) {
        val renderer = assertNotNull(renderer)
        val shown = renderer.count
        var last = player.position()
        assertEquals(from, last, "the position before playing on")
        val steps = (duration / 5.milliseconds).toInt()
        repeat(steps) {
            run(5.milliseconds)
            val now = player.position()
            assertTrue(now >= last, "the position went back from $last to $now")
            assertTrue(now <= from + 5.milliseconds * (it + 1) + 60.milliseconds, "the position ran ahead: $now")
            last = now
            if (renderer.count > shown) {
                val ahead = renderer.timestamps.last().micros - now.inWholeMicroseconds
                assertTrue(ahead < 60_000, "the picture of ${renderer.timestamps.last()} showed at $now")
            }
        }
        assertTrue(last > 4.seconds, "it played to $last")
        assertTrue(renderer.count - shown > 5, "the picture never joined")
    }

    @Test
    fun aJumpBeforeTheFirstPicturePlaysItsSoundThere() = runTest {
        for (playing in listOf(false, true)) {
            val harness = CoreHarness(this, script = late())
            val player = KitePlayer(harness.core)
            val heard = HeardFrom()
            player.attachAudioTap(heard)
            harness.openWithRenderer()
            if (playing) {
                player.play()
                harness.run(5.seconds)
            }
            val seeksBefore = harness.source.seeks
            assertEquals(SeekResult.Applied(Pts(2_500_000)), harness.core.seek(Pts(2_500_000), SeekMode.Precise), "playing $playing")
            assertEquals(1, harness.source.seeks - seeksBefore, "one seek of the source is enough")
            assertEquals(2.5.seconds, player.position())
            if (!playing) {
                harness.run(500.milliseconds)
                player.play()
            }
            harness.playsOnFrom(player, 2.5.seconds, 2.seconds)
            assertTrue(heard.starts.first() in 2_499_900..2_500_000, "the first sound after the jump: ${heard.starts.first()} us")
            harness.close()
        }
    }

    @Test
    fun itOpensAtTheStartOfItsSound() = runTest {
        val harness = CoreHarness(this, script = late())
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        assertEquals(Duration.ZERO, player.position(), "right after the open")
        harness.run(500.milliseconds)
        player.play()
        harness.playsOnFrom(player, Duration.ZERO, 5.seconds)
        harness.close()
    }

    /** The whole file is read, and its picture decoded, before the first sound comes out of the decoder. */
    @Test
    fun itOpensAtItsSoundThoughTheDecoderIsLate() = runTest {
        val harness = CoreHarness(this, script = late(), faults = FaultPlan().also { it.audioDecodeHiccup = 200.milliseconds })
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        assertEquals(Duration.ZERO, player.position())
        harness.close()
    }

    /** The first picture of a usual film stands a little after its sound, and a seek there still answers it. */
    @Test
    fun aPictureAMomentAfterTheTargetIsStillTheLanding() = runTest {
        val script = MediaScript(
            durationUs = 6_000_000,
            videoTimestampsUs = (21_000L until 6_000_000L step 40_000L).toList(),
            videoKeyframesUs = setOf(21_000L),
        )
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        assertEquals(SeekResult.Applied(Pts(21_000)), harness.core.seek(Pts.Zero, SeekMode.Precise))
        harness.close()
    }
}
