package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A stretch that the stream says it does not have holds the picture and is silent, and the position goes on (#1708). */
class StreamGapTest {

    private fun film(leftOut: LongRange?): MediaScript {
        val hole = 3_000_000L until 7_000_000L
        val pictures = (0 until 300).map { it * 40_000L }.filter { it !in hole }
        return MediaScript(
            durationUs = 12_000_000,
            videoTimestampsUs = pictures,
            videoKeyframesUs = pictures.filter { it % 1_000_000L == 0L }.toSet(),
            videoPacketUs = 40_000,
            hasAudio = false,
            additionalAudioTracks = listOf(ScriptedAudioTrack(index = 2, marker = 0.5f, packetHoleUs = hole)),
            leftOutUs = leftOut,
        )
    }

    @Test
    fun thePositionGoesOnThroughAGapOfTheStream() = runTest {
        val harness = CoreHarness(this, script = film(3_000_000L until 7_000_000L))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(5.seconds)
        val at = harness.core.position()
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)
        assertTrue(abs(at.inWholeMilliseconds - 5_000) < 300, "at ${at} after 5 s")
        assertEquals(75, harness.renderer!!.timestamps.size, "a picture from after the gap came early")
        harness.run(1.seconds)
        harness.sink.audibleValues.clear()
        harness.run(0.5.seconds)
        assertTrue(harness.sink.audibleValues.none { abs(it) > 0.0001f }, "heard ${harness.sink.audibleValues} in the gap")
        harness.run(2.seconds)
        assertTrue(harness.sink.audibleValues.any { abs(it - 0.5f) < 0.0001f }, "the sound did not come back")
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(200, harness.renderer!!.timestamps.size)
        harness.close()
    }

    @Test
    fun aHoleThatTheStreamDoesNotNameIsNotFilled() = runTest {
        val harness = CoreHarness(this, script = film(null))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(5.seconds)
        assertTrue(harness.core.position() >= 7.seconds, "at ${harness.core.position()}")
        harness.close()
    }
}
