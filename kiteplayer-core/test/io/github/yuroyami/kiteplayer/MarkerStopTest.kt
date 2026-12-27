@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A marker can stop playback at an exact moment, and play goes on from there with nothing missing (#1814). */
class MarkerStopTest {
    private val sound = MediaScript(durationUs = 6_000_000, hasVideo = false)
    private val film = MediaScript(durationUs = 6_000_000)
    private val state get() = { harness: CoreHarness -> harness.core.snapshots.value }

    private fun stop(at: Duration, id: String = "stop", resumeAfter: Duration? = null) = Marker(at, id, stops = true, resumeAfter = resumeAfter)

    private suspend fun TestScope.playing(script: MediaScript, vararg markers: Marker, speed: Double = 1.0): CoreHarness {
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer()
        harness.core.setMarkers(markers.toList())
        if (speed != 1.0) harness.core.setSpeed(speed)
        harness.core.play()
        return harness
    }

    private fun framesOf(script: MediaScript): Long =
        (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs * script.audioBufferFrames

    private fun CoreHarness.reached() = events.filterIsInstance<PlayerEvent.MarkerReached>().map { it.marker.id }

    private fun CoreHarness.standsAt(id: String, at: Duration, within: Duration = 2.milliseconds) {
        assertEquals(PlaybackStatus.Paused, state(this).status)
        assertEquals(id, state(this).stoppedAtMarker?.id)
        assertEquals(false, state(this).playRequested)
        assertTrue((core.position() - at).absoluteValue <= within, "${core.position()} is not $at")
    }

    @Test
    fun theLastSampleBeforeTheMarkerIsTheLastOneHeardAndPlayGoesOnWithTheNext() = runTest {
        val harness = playing(sound, stop(2.seconds))
        harness.run(4.seconds)
        harness.standsAt("stop", 2.seconds)
        // The scripted file states its times in whole microseconds, so its sample at 2 s is one off.
        assertTrue(harness.sink.framesPlayed - 96_000L in 0L..1L, "${harness.sink.framesPlayed}")
        assertEquals(listOf("stop"), harness.reached())
        assertEquals(0L, harness.core.stats.value.audioUnderruns, "a stop is no underrun")

        harness.core.play()
        harness.run(1.seconds)
        assertNull(state(harness).stoppedAtMarker)
        assertTrue((harness.core.position() - 3.seconds).absoluteValue < 60.milliseconds, "${harness.core.position()}")
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertEquals(framesOf(sound), harness.sink.framesPlayed, "every sample was heard once")
        assertEquals(listOf("stop"), harness.reached())
        assertEquals(0L, harness.core.stats.value.audioUnderruns)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun atDoubleSpeedTheSoundEndsAtTheMarkerToo() = runTest {
        val plain = playing(sound, speed = 2.0)
        plain.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, state(plain).status)
        val harness = playing(sound, stop(2.seconds), stop(4.seconds, "second"), speed = 2.0)
        harness.run(2.seconds)
        // The clock follows the line that the speed asks for, and the stretched sound lags it a little.
        harness.standsAt("stop", 2.seconds, 40.milliseconds)
        harness.core.play()
        harness.run(2.seconds)
        harness.standsAt("second", 4.seconds, 40.milliseconds)
        harness.core.play()
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Ended, state(harness).status)
        assertTrue(abs(harness.sink.framesPlayed - plain.sink.framesPlayed) < 2_400, "${harness.sink.framesPlayed} and ${plain.sink.framesPlayed}")
        assertEquals(0L, harness.core.stats.value.audioUnderruns)
        plain.close()
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun theLastPictureBeforeTheMarkerStays() = runTest {
        for (speed in listOf(1.0, 2.0)) {
            val harness = playing(film, stop(2.seconds), speed = speed)
            harness.run(4.seconds)
            harness.standsAt("stop", 2.seconds, 40.milliseconds)
            assertEquals(1_960_000L, checkNotNull(harness.renderer).timestamps.last().micros)
            harness.core.play()
            harness.run(1.seconds)
            val shown = harness.renderer.timestamps.map { it.micros }.filter { it in 1_800_000L..2_400_000L }
            assertEquals((1_800_000L..2_400_000L step 40_000L).toList(), shown, "no picture is missing or shown twice")
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun aFilmWithNoSoundStopsByItsPictures() = runTest {
        val harness = playing(film.copyWithoutSound(), stop(2.seconds))
        harness.run(4.seconds)
        harness.standsAt("stop", 2.seconds, 45.milliseconds)
        assertEquals(1_960_000L, checkNotNull(harness.renderer).timestamps.last().micros)
        harness.core.play()
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertTrue(harness.core.position() > 2_800.milliseconds, "${harness.core.position()}")
        assertEquals(listOf("stop"), harness.reached())
        harness.close()
    }

    private fun MediaScript.copyWithoutSound() = MediaScript(durationUs = durationUs, hasAudio = false)

    @Test
    fun twoMarkersCloseTogetherEachStop() = runTest {
        val harness = playing(sound, stop(2.seconds, "a"), Marker(2.seconds, "quiet"), stop(2_030.milliseconds, "b"))
        harness.run(3.seconds)
        harness.standsAt("a", 2.seconds)
        harness.core.play()
        harness.run(3.seconds)
        harness.standsAt("b", 2_030.milliseconds)
        assertTrue(harness.sink.framesPlayed - 97_440L in 0L..1L, "${harness.sink.framesPlayed}")
        assertEquals(listOf("a", "quiet", "b"), harness.reached())
        harness.core.play()
        harness.run(6.seconds)
        assertEquals(framesOf(sound), harness.sink.framesPlayed)
        harness.close()
    }

    @Test
    fun aMarkerInALoopStopsEachRoundAndTheLoopGoesOn() = runTest {
        for (at in listOf(1_500.milliseconds, 2_900.milliseconds, 3.seconds)) {
            val harness = playing(sound, stop(at))
            val reply = CompletableDeferred<Unit>()
            harness.core.post(CoreCommand.SetAbLoop(1.seconds, 3.seconds, reply))
            reply.await()
            repeat(3) { round ->
                harness.run(4.seconds)
                harness.standsAt("stop", at, 3.milliseconds)
                assertEquals(round + 1, harness.reached().size)
                harness.core.play()
            }
            harness.close()
            assertEquals(0, harness.ledger.liveCount)
        }
    }

    @Test
    fun aRepeatedItemStopsInEachPass() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false))
        harness.openWithRenderer()
        harness.core.setLoop(LoopMode.One)
        harness.core.setMarkers(listOf(stop(100.milliseconds)))
        harness.core.play()
        repeat(3) {
            harness.run(3.seconds)
            harness.standsAt("stop", 100.milliseconds)
            harness.core.play()
        }
        harness.close()
    }

    @Test
    fun aMarkerAtTheEndHoldsTheQueueAndARepeat() = runTest {
        val queue = CoreHarness(this, script = MediaScript(durationUs = 2_000_000, hasVideo = false))
        queue.core.openQueue(listOf(MediaItem("scripted://a"), MediaItem("scripted://b")), 0)
        val length = checkNotNull(state(queue).duration)
        queue.core.setMarkers(listOf(stop(length, "end")))
        queue.core.play()
        queue.run(5.seconds)
        assertEquals(0, state(queue).queueIndex)
        assertEquals("end", state(queue).stoppedAtMarker?.id)
        queue.core.play()
        queue.run(1.seconds)
        assertEquals(1, state(queue).queueIndex)
        assertEquals(PlaybackStatus.Playing, state(queue).status)
        assertNull(state(queue).stoppedAtMarker)
        queue.close()

        val repeat = playing(MediaScript(durationUs = 2_000_000, hasVideo = false), stop(length, "end"))
        repeat.core.setLoop(LoopMode.One)
        repeat.run(5.seconds)
        assertEquals("end", state(repeat).stoppedAtMarker?.id)
        repeat.core.play()
        repeat.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, state(repeat).status)
        repeat.close()
    }

    @Test
    fun aMarkerWithATimeGoesOnByItselfUnlessTheViewerPauses() = runTest {
        val harness = playing(sound, stop(2.seconds, resumeAfter = 3.seconds))
        harness.run(4.seconds)
        harness.standsAt("stop", 2.seconds)
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertTrue((harness.core.position() - 3.seconds).absoluteValue < 60.milliseconds, "${harness.core.position()}")
        harness.close()

        val held = playing(sound, stop(2.seconds, resumeAfter = 3.seconds))
        held.run(3.seconds)
        held.core.pause()
        held.run(10.seconds)
        held.standsAt("stop", 2.seconds)
        held.close()
    }

    @Test
    fun aSeekOverTheMarkerDoesNotStopAndASeekBackArmsItAgain() = runTest {
        val harness = playing(sound, stop(2.seconds))
        harness.run(1.seconds)
        harness.core.seek(Pts(3_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        harness.core.seek(Pts(1_500_000), SeekMode.Precise)
        harness.run(2.seconds)
        harness.standsAt("stop", 2.seconds)
        harness.core.seek(Pts(1_000_000), SeekMode.Precise)
        harness.run(100.milliseconds)
        assertNull(state(harness).stoppedAtMarker)
        harness.core.play()
        harness.run(2.seconds)
        harness.standsAt("stop", 2.seconds)
        assertEquals(listOf("stop", "stop"), harness.reached())
        harness.close()
    }

    @Test
    fun aMarkerSetTooLateStopsAMomentAfterIt() = runTest {
        for (script in listOf(sound, film)) {
            val harness = playing(script)
            harness.run(1.seconds)
            val at = harness.core.position() + 30.milliseconds
            harness.core.setMarkers(listOf(stop(at)))
            harness.run(1.seconds)
            harness.standsAt("stop", at, 60.milliseconds)
            harness.core.play()
            harness.run(1.seconds)
            assertEquals(PlaybackStatus.Playing, state(harness).status)
            assertTrue(harness.core.position() > at + 800.milliseconds, "${harness.core.position()}")
            harness.close()
        }
    }

    @Test
    fun aMarkerTakenAwayLetsPlaybackPass() = runTest {
        val harness = playing(sound, stop(2.seconds))
        harness.run(1.seconds)
        harness.core.setMarkers(emptyList())
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Playing, state(harness).status)
        assertEquals(0L, harness.core.stats.value.audioUnderruns)
        harness.close()
    }

    @Test
    fun aStopWithARateConversionLosesNothing() = runTest {
        suspend fun frames(vararg markers: Marker): Long {
            val harness = CoreHarness(this, script = sound, sinkAccepts = io.github.yuroyami.kiteplayer.spi.AudioFormat(44_100, 2, io.github.yuroyami.kiteplayer.spi.SampleFormat.F32))
            harness.openWithRenderer()
            harness.core.setMarkers(markers.toList())
            harness.core.play()
            repeat(markers.size + 1) {
                harness.run(7.seconds)
                if (state(harness).status == PlaybackStatus.Paused) harness.core.play()
            }
            assertEquals(PlaybackStatus.Ended, state(harness).status)
            assertEquals(markers.map { it.id }, harness.reached())
            harness.close()
            return harness.sink.framesPlayed
        }
        val plain = frames()
        val stopped = frames(stop(1.seconds, "a"), stop(2_345.milliseconds, "b"), stop(4.seconds, "c"))
        assertTrue(abs(plain - stopped) < 100, "$stopped and $plain")
    }
}
