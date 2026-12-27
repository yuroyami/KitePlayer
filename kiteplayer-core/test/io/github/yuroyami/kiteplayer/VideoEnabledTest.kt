@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.CoreCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Parking video decoding in place, without reopening anything.
 *
 * The only way to stop the video lane spending CPU was to deselect the track, and that reopens the
 * container and seeks back to where playback was. An application going to the background wants the
 * decoder to stop NOW and the picture to come back on return, and it wants neither of those to cost
 * a reopen: on a network source a reopen is a fresh request, and on any source it is a seek the
 * user did not ask for.
 *
 * So the packets are discarded before the decoder instead. Nothing else changes: audio keeps
 * playing, subtitles keep timing, the container stays open on the same read position.
 *
 * The counter that proves it is `decodedVideoFrames`, because it counts frames that came OUT of the
 * decoder. A parked lane must leave it perfectly still while the clock keeps moving, which is the
 * pair of facts no single assertion can fake.
 */
class VideoEnabledTest {

    private suspend fun CoreHarness.setVideoEnabled(enabled: Boolean) {
        core.post(CoreCommand.SetVideoEnabled(enabled, CompletableDeferred()))
        run(20.milliseconds)
    }

    /**
     * The background policy turns the picture off and on around every trip away from the app,
     * and an item with no picture has nothing to bring back: the seek that brings a picture back
     * only broke its sound (#834).
     */
    @Test
    fun aPictureSwitchOnAnItemWithNoPictureSeeksNothing() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000, hasVideo = false))
        harness.open()
        harness.core.play()
        harness.run(500.milliseconds)
        val seeks = harness.source.seeks
        harness.setVideoEnabled(false)
        harness.run(200.milliseconds)
        harness.setVideoEnabled(true)
        harness.run(300.milliseconds)
        assertEquals(seeks, harness.source.seeks, "an item with no picture was sought on the way back")
        assertTrue(harness.events.none { it is PlayerEvent.SeekCompleted }, "a seek completed")
        harness.close()
    }

    /**
     * Cover art is one picture at the start of the file, so a seek to bring it back never gets a
     * picture, and the song stalled in Buffering after the switch came back on (#1024).
     */
    @Test
    fun aPictureSwitchOnASongWithCoverArtSeeksNothingAndPlaysOn() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000, videoIsCoverArt = true))
        harness.open()
        harness.core.play()
        harness.run(500.milliseconds)
        val seeks = harness.source.seeks
        harness.setVideoEnabled(false)
        harness.run(300.milliseconds)
        harness.setVideoEnabled(true)
        val positionAfter = harness.core.position()
        harness.run(1_000.milliseconds)
        assertEquals(seeks, harness.source.seeks, "a song's cover art was sought on the way back")
        assertTrue(harness.events.none { it is PlayerEvent.SeekCompleted }, "a seek completed")
        assertTrue(harness.core.position() > positionAfter + 500.milliseconds, "the song did not play on")
        harness.close()
    }

    @Test
    fun `parking stops the decoder while the clock keeps moving`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)

        val opensBefore = harness.backend.openCalls
        harness.setVideoEnabled(false)
        // One settling stretch: packets already inside the decoder still come out, and parking the
        // lane cannot un-decode them.
        harness.run(200.milliseconds)

        val framesAtPark = harness.core.stats.value.decodedVideoFrames
        val positionAtPark = harness.core.position()
        harness.run(500.milliseconds)

        assertEquals(
            framesAtPark,
            harness.core.stats.value.decodedVideoFrames,
            "a parked lane decoded more frames",
        )
        assertTrue(
            harness.core.position() > positionAtPark,
            "the clock stopped when only the video lane was asked to",
        )
        assertEquals(
            opensBefore,
            harness.backend.openCalls,
            "parking reopened the container, which is the whole thing it exists to avoid",
        )
        harness.close()
    }

    @Test
    fun `resuming brings the decoder back`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)
        harness.setVideoEnabled(false)
        harness.run(300.milliseconds)

        val parked = harness.core.stats.value.decodedVideoFrames
        val opensBefore = harness.backend.openCalls
        harness.setVideoEnabled(true)
        harness.run(500.milliseconds)

        assertTrue(
            harness.core.stats.value.decodedVideoFrames > parked,
            "the decoder did not come back: still at $parked frames",
        )
        assertEquals(opensBefore, harness.backend.openCalls, "resuming reopened the container")
        harness.close()
    }

    @Test
    fun `the snapshot says which way it is`() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.openWithRenderer()
        harness.run(50.milliseconds)
        assertTrue(harness.core.snapshots.value.videoEnabled, "video starts enabled")
        harness.setVideoEnabled(false)
        assertEquals(false, harness.core.snapshots.value.videoEnabled)
        harness.setVideoEnabled(true)
        assertEquals(true, harness.core.snapshots.value.videoEnabled)
        harness.close()
    }

    @Test
    fun `a player configured without video opens parked`() = runTest {
        // For an application that knows from the start it is only playing sound: no first frame is
        // decoded at all, rather than one decoded and then thrown away.
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 5_000_000),
            config = PlayerConfig(videoEnabled = false),
        )
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)

        assertEquals(
            0L,
            harness.core.stats.value.decodedVideoFrames,
            "a player opened with video disabled decoded a frame anyway",
        )
        assertEquals(false, harness.core.snapshots.value.videoEnabled)
        assertTrue(harness.core.position().inWholeMilliseconds > 0, "audio did not play either")
        harness.close()
    }

    @Test
    fun `parking is not a frame drop`() = runTest {
        // The drop counters mean the engine could not keep up. Parking is a decision, so counting
        // it as a drop would turn every backgrounded app into a performance bug report.
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)
        harness.setVideoEnabled(false)
        val dropsBefore = harness.core.stats.value.droppedFramesDecode
        harness.run(500.milliseconds)
        assertEquals(
            dropsBefore,
            harness.core.stats.value.droppedFramesDecode,
            "parking was counted as a decode drop",
        )
        harness.close()
    }


    /** #1838: nothing is read then, so the seek waited ten seconds for a picture and failed. */
    @Test
    fun aSeekInASilentFilmArrivesWhileItsPictureIsOff() = runTest {
        for (playing in listOf(true, false)) {
            for (mode in SeekMode.entries) {
                val case = "$mode, playing $playing"
                val harness = CoreHarness(this, script = MediaScript(durationUs = 8_000_000, hasAudio = false))
                harness.openWithRenderer()
                if (playing) harness.core.play()
                harness.run(500.milliseconds)
                harness.setVideoEnabled(false)
                val asked = testScheduler.currentTime
                harness.core.seek(Pts(5_000_000), mode)
                assertTrue(testScheduler.currentTime - asked < 1_000, "$case: ${testScheduler.currentTime - asked} ms")
                assertEquals(5.seconds, harness.core.position(), case)
                harness.run(500.milliseconds)
                assertEquals(if (playing) PlaybackStatus.Playing else PlaybackStatus.Paused, harness.core.snapshots.value.status, case)
                val before = harness.renderer!!.count
                harness.setVideoEnabled(true)
                harness.run(500.milliseconds)
                val first = harness.renderer.timestamps.getOrNull(before)?.micros ?: error("$case: no picture; ${harness.core.snapshots.value.status} ${harness.core.position()}")
                assertTrue(first in 4_900_000..5_600_000, "$case: the picture came back at $first")
                harness.close()
            }
        }
    }

    /** Its packets were thrown away while the picture was off, so it stood still until the next keyframe. */
    @Test
    fun aPausedFilmPlaysOnWithItsPictureAfterItWasOff() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, keyframeIntervalUs = 10_000_000))
        harness.openWithRenderer()
        harness.setVideoEnabled(false)
        harness.run(3.seconds)
        harness.setVideoEnabled(true)
        harness.run(500.milliseconds)
        val before = harness.renderer!!.count
        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.renderer.count - before > 15, "${harness.renderer.count - before} pictures in a second")
        harness.close()
    }

    /** Each visit to the background moved a paused film on by a picture. */
    @Test
    fun aPausedFilmStandsStillWhileItsPictureGoesOffAndOn() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3012.milliseconds)
        harness.core.pause()
        harness.run(200.milliseconds)
        val shown = harness.renderer!!.timestamps.last()
        val at = harness.core.position()
        repeat(3) {
            harness.setVideoEnabled(false)
            harness.run(300.milliseconds)
            val before = harness.renderer.count
            harness.setVideoEnabled(true)
            harness.run(500.milliseconds)
            assertTrue(harness.renderer.count > before, "the picture came back")
            assertEquals(shown, harness.renderer.timestamps.last())
            assertEquals(at, harness.core.position())
        }
        harness.core.play()
        harness.run(1.seconds)
        assertTrue(harness.core.position() > at + 800.milliseconds, "it plays on: ${harness.core.position()}")
        harness.close()
    }

    @Test
    fun aStepWithThePictureOffIsRefusedAtOnce() = runTest {
        for (hasAudio in listOf(true, false)) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 8_000_000, hasAudio = hasAudio))
            harness.openWithRenderer()
            harness.core.seek(Pts(2_000_000), SeekMode.Precise)
            harness.setVideoEnabled(false)
            val asked = testScheduler.currentTime
            for (direction in StepDirection.entries) {
                val refusal = assertFailsWith<IllegalStateException> { harness.core.stepFrame(direction) }
                assertTrue("picture is turned off" in refusal.message.orEmpty(), refusal.message)
            }
            assertEquals(asked, testScheduler.currentTime)
            harness.close()
        }
    }

    /** The background policy turns the picture off and on around each trip away from the app (#1859). */
    @Test
    fun theSoundPlaysOnWhileThePictureGoesOffAndComesBack() = runTest(timeout = 4.minutes) {
        for (away in listOf(200.milliseconds, 2.seconds, 7.seconds)) for (seekable in listOf(true, false)) for (separate in listOf(false, true)) {
            val asked = "away $away, seekable $seekable, separate $separate"
            val media = MediaScript(durationUs = 30_000_000, seekable = seekable, keyframeIntervalUs = 2_000_000, separateAudioRenditions = separate)
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(3.seconds)
            val statuses = mutableSetOf<PlaybackStatus>()
            val watch = backgroundScope.launch { harness.core.snapshots.collect { statuses += it.status } }
            val began = testScheduler.currentTime
            val from = harness.core.position()
            val pictures = harness.renderer!!.timestamps.size
            harness.setVideoEnabled(false)
            harness.run(away)
            harness.setVideoEnabled(true)
            val backAt = harness.core.position()
            harness.run(1.seconds)
            val shown = harness.renderer.timestamps.drop(pictures).map { it.micros }.filter { it >= backAt.inWholeMicroseconds }
            if (seekable || !separate) {
                assertTrue(shown.isNotEmpty() && shown.first() < (backAt + 200.milliseconds).inWholeMicroseconds, "$asked: back at $backAt, shown $shown")
                assertTrue(shown.size > 18, "$asked: back at $backAt, shown $shown")
            }
            val lost = (testScheduler.currentTime - began).milliseconds - (harness.core.position() - from)
            // As in aPictureTooLargeToKeepComesBackToo.
            assertTrue(lost.absoluteValue < if (separate) 25.milliseconds else 20.milliseconds, "$asked: the position lost $lost")
            assertEquals(setOf(PlaybackStatus.Playing), statuses, asked)
            assertTrue(harness.events.none { it is PlayerEvent.SeekCompleted }, asked)
            harness.run(28.seconds)
            assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status, "$asked: ${harness.core.debugState}")
            assertTrue(harness.sink.framesPlayed >= 30L * 48_000 - 1_000, "$asked: heard ${harness.sink.framesPlayed}")
            watch.cancel()
            harness.close()
        }
    }

    /** A sound alone ends at its end, with the picture off and its packets kept. */
    @Test
    fun aFilmEndsWithItsPictureOff() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1.seconds)
        harness.setVideoEnabled(false)
        harness.run(5.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        harness.close()
    }

    /** A picture too large to keep gives way to the sound, and is read again as it comes back. */
    @Test
    fun aPictureTooLargeToKeepComesBackToo() = runTest {
        val config = PlayerConfig(buffer = BufferPolicy(totalBytes = 100_000, totalDuration = 5.seconds))
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000, keyframeIntervalUs = 4_000_000), config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(2.seconds)
        harness.setVideoEnabled(false)
        harness.run(6.seconds)
        val pictures = harness.renderer!!.timestamps.size
        val from = harness.core.position()
        val began = testScheduler.currentTime
        harness.setVideoEnabled(true)
        harness.run(2.seconds)
        assertTrue(harness.renderer.timestamps.size - pictures > 40, "${harness.renderer.timestamps.drop(pictures)}")
        val lost = (testScheduler.currentTime - began).milliseconds - (harness.core.position() - from)
        // The script starts the sound it reads again on the keyframe and not on a packet, which costs a part of one.
        assertTrue(lost.absoluteValue < 25.milliseconds, "the position lost $lost")
        harness.close()
    }

    /** Sound read far ahead lets a picture of a high bitrate go only so far over the memory limit (#1842). */
    @Test
    fun aPictureThatComesBackKeepsToTheMemoryLimit() = runTest {
        val limit = 2_000_000
        val picture = 64_000
        val config = PlayerConfig(buffer = BufferPolicy(totalBytes = limit.toLong(), totalDuration = 60.seconds))
        val script = MediaScript(durationUs = 120_000_000, keyframeIntervalUs = 200_000_000, videoPacketBytes = picture)
        val harness = CoreHarness(this, script = script, config = config)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(2.seconds)
        harness.setVideoEnabled(false)
        harness.run(20.seconds)
        val shown = harness.renderer!!.timestamps.size
        val soundPackets = harness.ledger.liveCount
        harness.setVideoEnabled(true)
        var most = 0
        repeat(500) {
            harness.run(10.milliseconds)
            most = maxOf(most, harness.ledger.liveCount - soundPackets)
        }
        assertTrue(harness.renderer.timestamps.size - shown > 100, "the picture did not come back")
        assertTrue(most * picture < 3 * limit, "$most pictures of $picture bytes were held")
        harness.close()
    }

    /** Quick changes and jumps between them leave the picture and the sound where the viewer is. */
    @Test
    fun aPictureSwitchedQuicklyFollowsEachJump() = runTest {
        for (separate in listOf(false, true)) for (to in listOf(1.seconds, 20.seconds)) {
            val asked = "separate $separate, to $to"
            val media = MediaScript(durationUs = 30_000_000, keyframeIntervalUs = 2_000_000, separateAudioRenditions = separate)
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(5.seconds)
            repeat(3) {
                harness.setVideoEnabled(false)
                harness.setVideoEnabled(true)
            }
            harness.core.seek(io.github.yuroyami.kiteplayer.Pts(to.inWholeMicroseconds), SeekMode.Precise)
            harness.setVideoEnabled(false)
            harness.setVideoEnabled(true)
            harness.run(1.seconds)
            val pictures = harness.renderer!!.timestamps.size
            harness.run(1.seconds)
            val at = harness.core.position()
            assertTrue(at > to + 1.5.seconds && at < to + 2.1.seconds, "$asked: at $at")
            val shown = harness.renderer.timestamps.drop(pictures).map { it.micros }
            assertTrue(shown.size > 18, "$asked: shown $shown")
            assertTrue(at.inWholeMicroseconds - shown.last() < 100_000, "$asked: at $at, shown $shown")
            harness.core.post(io.github.yuroyami.kiteplayer.internal.CoreCommand.Pause(kotlinx.coroutines.CompletableDeferred()))
            harness.setVideoEnabled(false)
            harness.run(200.milliseconds)
            harness.setVideoEnabled(true)
            harness.core.play()
            harness.run(1.seconds)
            assertTrue(harness.core.position().inWholeMicroseconds - harness.renderer.timestamps.last().micros < 100_000, "$asked: after a pause")
            harness.close()
        }
    }

    /** Another angle of the film takes the screen, and the first one comes back, with the sound untouched (#1859). */
    @Test
    fun theSoundPlaysOnThroughAChangeOfPicture() = runTest {
        val media = MediaScript(durationUs = 30_000_000, keyframeIntervalUs = 2_000_000, otherAngleIndex = 7)
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(3.seconds)
        val statuses = mutableSetOf<PlaybackStatus>()
        val watch = backgroundScope.launch { harness.core.snapshots.collect { statuses += it.status } }
        for (angle in listOf(7, 0, 7)) {
            val began = testScheduler.currentTime
            val from = harness.core.position()
            val pictures = harness.renderer!!.timestamps.size
            assertEquals(TrackChange.Applied(TrackKind.Video, TrackId(angle)), harness.core.selectTrack(TrackKind.Video, TrackId(angle)))
            assertEquals(TrackId(angle), harness.core.snapshots.value.tracks.selectedVideo)
            harness.run(1.seconds)
            val shown = harness.renderer.timestamps.drop(pictures).map { it.micros }
            assertTrue(shown.size > 18, "angle $angle: shown $shown")
            assertTrue(shown.first() >= from.inWholeMicroseconds && shown.first() < (from + 200.milliseconds).inWholeMicroseconds, "angle $angle from $from: shown $shown")
            val lost = (testScheduler.currentTime - began).milliseconds - (harness.core.position() - from)
            // As in aPictureTooLargeToKeepComesBackToo.
            assertTrue(lost.absoluteValue < 25.milliseconds, "angle $angle: the position lost $lost")
            assertEquals(setOf(angle), harness.source.selectionHistory.last() intersect setOf(0, 7))
        }
        assertEquals(setOf(PlaybackStatus.Playing), statuses)
        harness.core.seek(Pts(28_000_000), SeekMode.Precise)
        assertEquals(TrackId(7), harness.core.snapshots.value.tracks.selectedVideo)
        harness.run(3.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        watch.cancel()
        harness.close()
    }
}
