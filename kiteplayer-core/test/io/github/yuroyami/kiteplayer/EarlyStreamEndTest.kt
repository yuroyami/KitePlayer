package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.captionTrackIndex
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A stream that ends long before the others, or has a long hole (#570). The reads fill the whole
 * read-ahead with the other streams and find its queue empty. That stream is then over for now:
 * the others play on with nothing dropped, and it plays again when it gives packets again.
 */
class EarlyStreamEndTest {

    private fun CoreHarness.cuts(): List<PlaybackWarning> = events
        .filterIsInstance<PlayerEvent.Warning>()
        .map { it.warning }
        .filterIsInstance<PlaybackWarning.PathologicalInterleaving>()

    /** The sample frames the engine gave the device. It gives none while a sound is over. */
    private fun CoreHarness.heardFrames(): Long = sink.framesPlayed

    private fun CoreHarness.shownCaptions(): List<String> =
        core.subtitleCues.value.filterIsInstance<SubtitleCue.Text>().map { it.plainText }.filter { it.isNotEmpty() }

    private fun shortSound(endUs: Long = 3_000_000) = MediaScript(
        durationUs = 40_000_000,
        hasAudio = false,
        additionalAudioTracks = listOf(ScriptedAudioTrack(index = 2, marker = 0.5f, packetEndUs = endUs)),
    )

    @Test
    fun aSoundThatEndsBeforeThePictureLeavesThePicturePlaying() = runTest {
        val harness = CoreHarness(this, script = shortSound())
        harness.openWithRenderer()
        assertEquals(TrackId(2), harness.core.snapshots.value.tracks.selectedAudio)
        harness.core.play()
        harness.run(20.seconds)
        // The picture goes on at its own pace, neither held nor hurried.
        val midway = harness.core.position().inWholeMicroseconds
        assertTrue(abs(midway - 20_000_000) < 500_000, "20 s in, the position is $midway")
        harness.run(25.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(1000, harness.renderer!!.timestamps.size, "pictures were lost")
        assertTrue(harness.cuts().isEmpty(), "a file interleaved well was cut: ${harness.cuts()}")
        assertTrue(PlaybackStatus.Buffering !in harness.core.statusHistory, "${harness.core.statusHistory}")
        assertEquals(TrackId(2), harness.core.snapshots.value.tracks.selectedAudio, "the sound stays the track chosen")
        harness.close()
    }

    @Test
    fun aPictureThatEndsBeforeTheSoundLeavesTheSoundPlaying() = runTest {
        val media = MediaScript(
            durationUs = 40_000_000,
            videoTimestampsUs = (0 until 75).map { it * 40_000L },
            videoKeyframesUs = (0 until 75 step 10).map { it * 40_000L }.toSet(),
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(45.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val heard = harness.heardFrames()
        assertTrue(heard >= 40L * 48_000 - 4_800, "sound was lost: heard $heard of ${40 * 48_000} frames")
        assertEquals(75, harness.renderer!!.timestamps.size)
        assertTrue(harness.cuts().isEmpty(), "a file interleaved well was cut: ${harness.cuts()}")
        harness.close()
    }

    /** A decoder that keeps pictures back until it gets more gives them once the film's picture is over (#1920). */
    @Test
    fun theLastPicturesOfAFilmDoNotWaitForMinutesOfSound() = runTest {
        val media = MediaScript(
            durationUs = 400_000_000,
            videoTimestampsUs = (0 until 75).map { it * 40_000L },
            videoKeyframesUs = (0 until 75 step 10).map { it * 40_000L }.toSet(),
            picturesHeldBack = 2,
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(4.seconds)
        assertEquals(75, harness.renderer!!.timestamps.size)
        val held = harness.ledger.liveCount
        assertTrue(held < 3_000, "$held packets of sound were read ahead")
        harness.close()
    }

    @Test
    fun aSoundWithALongHolePlaysAgainAfterIt() = runTest {
        val media = MediaScript(
            durationUs = 60_000_000,
            hasAudio = false,
            additionalAudioTracks = listOf(
                ScriptedAudioTrack(index = 2, marker = 0.5f, packetHoleUs = 3_000_000L until 50_000_000L),
            ),
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(48.seconds)
        val beforeTheReturn = harness.heardFrames()
        assertTrue(abs(beforeTheReturn - 3L * 48_000) < 4_800, "heard $beforeTheReturn frames before the hole ended")
        harness.run(5.seconds)
        harness.sink.audibleValues.clear()
        harness.run(4.seconds)
        assertTrue(harness.sink.audibleValues.any { abs(it - 0.5f) < 0.0001f }, "the sound did not come back: ${harness.sink.audibleValues}")
        harness.run(8.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val heard = harness.heardFrames()
        // Three seconds before the hole and ten after it, less what the return may cost.
        assertTrue(heard >= 13L * 48_000 - 24_000, "heard $heard of ${13 * 48_000} frames")
        assertEquals(1500, harness.renderer!!.timestamps.size, "pictures were lost")
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    @Test
    fun aPictureWithALongHoleShowsAgainAfterIt() = runTest {
        val before = (0 until 75).map { it * 40_000L }
        val after = (0 until 250).map { 50_000_000L + it * 40_000L }
        val media = MediaScript(
            durationUs = 60_000_000,
            videoTimestampsUs = before + after,
            videoKeyframesUs = (before + after).filterIndexed { index, _ -> index % 10 == 0 }.toSet() + 50_000_000L,
            videoPacketUs = 40_000,
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(65.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val shown = harness.renderer!!.timestamps.map { it.micros }
        assertEquals(75, shown.count { it < 50_000_000 })
        assertEquals(250, shown.count { it >= 50_000_000 }, "the picture did not come back whole")
        val heard = harness.heardFrames()
        assertTrue(heard >= 60L * 48_000 - 4_800, "sound was lost: heard $heard of ${60 * 48_000} frames")
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    @Test
    fun aPictureWithTwoLongHolesShowsAgainAfterEach() = runTest {
        val first = (0 until 75).map { it * 40_000L }
        val second = (0 until 75).map { 50_000_000L + it * 40_000L }
        val third = (0 until 250).map { 100_000_000L + it * 40_000L }
        val all = first + second + third
        val media = MediaScript(
            durationUs = 110_000_000,
            videoTimestampsUs = all,
            videoKeyframesUs = all.filterIndexed { index, _ -> index % 10 == 0 }.toSet() + 50_000_000L + 100_000_000L,
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(115.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val shown = harness.renderer!!.timestamps.map { it.micros }
        assertEquals(75, shown.count { it < 50_000_000 })
        assertEquals(75, shown.count { it in 50_000_000 until 100_000_000 }, "the picture did not come back after the first hole")
        assertEquals(250, shown.count { it >= 100_000_000 }, "the picture did not come back after the second hole")
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    @Test
    fun theCaptionsInsideAPictureComeBackWithItAfterALongHole() = runTest {
        val before = (0 until 75).map { it * 40_000L }
        val after = (0 until 250).map { 50_000_000L + it * 40_000L }
        val media = MediaScript(
            durationUs = 60_000_000,
            videoTimestampsUs = before + after,
            videoKeyframesUs = (before + after).filterIndexed { index, _ -> index % 10 == 0 }.toSet() + 50_000_000L,
            videoPacketUs = 40_000,
            videoCaptions = { pts ->
                when (pts) {
                    1_000_000L -> "HELLO"
                    2_000_000L -> SCRIPTED_CAPTION_CLEAR
                    52_000_000L -> "AGAIN"
                    54_000_000L -> "MORE"
                    else -> null
                }
            },
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(1500.milliseconds)
        assertIs<TrackChange.Applied>(harness.core.selectTrack(TrackKind.Subtitle, TrackId(captionTrackIndex(0))))
        harness.run(500.milliseconds)
        assertEquals(listOf("HELLO"), harness.shownCaptions())
        val flushes = ScriptedCaptionDecoderFactory.flushes
        harness.run(51.seconds)
        assertEquals(listOf("AGAIN"), harness.shownCaptions(), "at ${harness.core.position()}")
        harness.run(2.seconds)
        assertEquals(listOf("MORE"), harness.shownCaptions(), "at ${harness.core.position()}")
        // No flush for the return. A caption decoder remembers its screen from packet to packet.
        assertEquals(0, ScriptedCaptionDecoderFactory.flushes - flushes, "flushes of the caption decoder")
        harness.close()
    }

    @Test
    fun aSeekBackFromAfterTheSoundEndedPlaysTheSoundAgain() = runTest {
        val harness = CoreHarness(this, script = shortSound())
        harness.openWithRenderer()
        harness.core.play()
        harness.run(10.seconds)
        harness.core.seek(Pts(1_000_000), SeekMode.Precise)
        harness.sink.audibleValues.clear()
        harness.run(1.seconds)
        // A seek changes the sign and the scale of the scripted samples, so any sound counts.
        assertTrue(harness.sink.audibleValues.any { it != 0f }, "no sound after the seek back: ${harness.sink.audibleValues}")
        // And forward again, to where the sound has ended: the picture plays from there.
        harness.core.seek(Pts(20_000_000), SeekMode.Precise)
        val shown = harness.renderer!!.timestamps.size
        harness.run(5.seconds)
        val position = harness.core.position().inWholeMicroseconds
        assertTrue(abs(position - 25_000_000) < 1_000_000, "5 s after the seek to 20 s, the position is $position")
        assertTrue(harness.renderer!!.timestamps.size - shown >= 100, "the picture stopped after the seek")
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    /**
     * Once the sound has ended, the ring's last anchor stays at its last sample while the clock
     * runs on with the picture, so a pause in the silent tail must not move the position back to
     * the end of the sound (#818).
     */
    @Test
    fun aPauseAfterTheSoundEndedKeepsThePosition() = runTest {
        val harness = CoreHarness(this, script = shortSound(endUs = 10_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(20.seconds)
        val playing = harness.core.position().inWholeMicroseconds
        assertTrue(abs(playing - 20_000_000) < 500_000, "20 s in, the position is $playing")
        harness.core.pause()
        harness.run(1.seconds)
        val paused = harness.core.position().inWholeMicroseconds
        assertTrue(abs(paused - playing) < 200_000, "a pause at $playing moved the position to $paused")
        harness.run(2.seconds)
        assertTrue(abs(harness.core.position().inWholeMicroseconds - playing) < 200_000, "the paused position moved later")
        // And at the end of the picture the position stays at the end, not at the end of the sound.
        harness.core.play()
        harness.run(25.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val ended = harness.core.position().inWholeMicroseconds
        assertTrue(ended > 39_000_000, "once ended, the position is $ended")
        harness.close()
    }

    /**
     * After the sound has ended no buffer carries a speed change into the timeline, so the position
     * and the picture used to keep the old rate while setSpeed said it worked (#820).
     */
    @Test
    fun aSpeedChangeAfterTheSoundEndedReachesThePosition() = runTest {
        val harness = CoreHarness(this, script = shortSound(endUs = 10_000_000))
        harness.openWithRenderer()
        harness.core.play()
        harness.run(15.seconds)
        val before = harness.core.position().inWholeMicroseconds
        harness.core.setSpeed(2.0)
        harness.run(5.seconds)
        val after = harness.core.position().inWholeMicroseconds
        assertTrue(abs(after - before - 10_000_000) < 300_000, "5 s at double speed went from $before to $after")
        val shown = harness.renderer!!.timestamps.last().micros
        assertTrue(abs(shown - after) < 300_000, "the picture on screen is at $shown, the position at $after")
        harness.close()
    }

    /**
     * A pause just before the end used to let the end-of-stream deadlines run through it, so the
     * next play ended the item at once with its last sound unheard (#801).
     */
    @Test
    fun aLongPauseJustBeforeTheEndStillPlaysTheLastSound() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 5_000_000, hasVideo = false))
        harness.open()
        harness.core.play()
        harness.run(4_850.milliseconds)
        harness.core.pause()
        harness.run(20.seconds)
        assertTrue(PlaybackStatus.Ended !in harness.core.statusHistory, "the item ended while paused")
        val heard = harness.heardFrames()
        harness.core.play()
        harness.run(200.milliseconds)
        assertTrue(harness.core.snapshots.value.status != PlaybackStatus.Ended, "the play ended the item at once")
        harness.run(2.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        val tail = harness.heardFrames() - heard
        assertTrue(tail > 48_000 / 10, "only $tail frames of the last sound were heard")
        harness.close()
    }

    /** A stream that is over has nothing left to buffer, so it does not hold the figure at zero (#1233). */
    @Test
    fun aStreamThatEndedDoesNotHideWhatTheOtherHasBuffered() = runTest {
        for (script in listOf(
            MediaScript(durationUs = 120_000_000, videoIsCoverArt = true, videoEndUs = 40_000),
            MediaScript(durationUs = 120_000_000, videoEndUs = 2_000_000),
            MediaScript(
                durationUs = 120_000_000,
                hasAudio = false,
                additionalAudioTracks = listOf(ScriptedAudioTrack(index = 1, marker = 1f, packetEndUs = 2_000_000)),
            ),
        )) {
            val harness = CoreHarness(this, script = script)
            harness.openWithRenderer()
            harness.core.play()
            harness.run(5.seconds)
            val ahead = harness.core.progress.value.bufferedAhead
            assertTrue(ahead > 5.seconds, "nothing is shown as buffered: $ahead")
            harness.close()
        }
    }

    /** FFmpeg can write all the sound of a slide film before its first slide (#1920). */
    @Test
    fun aFilmWithItsPicturesBehindItsSoundPlaysWhole() = runTest {
        val slides = List(4) { it * 40_000_000L }
        val media = MediaScript(
            durationUs = 160_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), videoPacketUs = 40_000,
            soundBeforePictures = true,
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(165.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(slides, harness.renderer!!.timestamps.map { it.micros })
        assertTrue(harness.heardFrames() >= 159L * 48_000, "heard ${harness.heardFrames()} frames")
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    /** The sound fills the read-ahead before the next slide is read. */
    @Test
    fun aJumpIntoASlidePlaysOnAtOnce() = runTest {
        val slides = listOf(0L, 60_000_000L) + List(12) { 70_000_000L + it * 10_000_000L }
        for (at in listOf(20, 45, 58, 65)) {
            val media = MediaScript(durationUs = 200_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), videoPacketUs = 40_000)
            val harness = CoreHarness(this, script = media)
            val began = testScheduler.currentTime
            harness.openWithRenderer()
            assertTrue(testScheduler.currentTime - began < 1_000, "the open took ${testScheduler.currentTime - began} ms")
            harness.core.seek(Pts(at * 1_000_000L), SeekMode.Precise)
            harness.core.play()
            harness.run(3.seconds)
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status, "at $at s: ${harness.core.debugState}")
            assertTrue(harness.core.position() > (at + 2).seconds, "at $at s: ${harness.core.position()}")
            harness.run(20.seconds)
            assertTrue(harness.core.position() > (at + 22).seconds, "at $at s: ${harness.core.position()}")
            assertTrue(harness.renderer!!.timestamps.last().micros == slides.last { it <= harness.core.position().inWholeMicroseconds }, "at $at s: ${harness.renderer.timestamps}")
            harness.close()
        }
    }

    /** MP4 says how long each slide stands, and a decoder gives one only after it has the next ones (#1920). */
    @Test
    fun slidesWithTheirTrueLengthPlayWhole() = runTest(timeout = 4.minutes) {
        val slides = List(8) { it * 40_000_000L }
        fun media(heldBack: Int) = MediaScript(
            durationUs = 320_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), picturesHeldBack = heldBack,
        )
        for (heldBack in listOf(0, 2)) {
            val harness = CoreHarness(this, script = media(heldBack))
            harness.openWithRenderer()
            harness.core.play()
            harness.run(39.seconds)
            assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status, "$heldBack held back: ${harness.core.debugState}")
            harness.run(3.seconds)
            assertEquals(40_000_000L, harness.renderer!!.timestamps.last().micros, "$heldBack held back, at ${harness.core.position()}")
            harness.run(280.seconds)
            assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
            assertEquals(slides, harness.renderer.timestamps.map { it.micros })
            assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
            harness.close()
        }
    }

    @Test
    fun aJumpIntoSlidesWithTheirTrueLengthPlaysOn() = runTest {
        val slides = List(8) { it * 40_000_000L }
        fun media(heldBack: Int) = MediaScript(
            durationUs = 320_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), picturesHeldBack = heldBack,
        )
        for (heldBack in listOf(0, 2)) for (at in listOf(45, 90, 118)) {
            val harness = CoreHarness(this, script = media(heldBack))
            harness.openWithRenderer()
            harness.core.seek(Pts(at * 1_000_000L), SeekMode.Precise)
            harness.core.play()
            harness.run(6.seconds)
            assertTrue(harness.core.position() > (at + 4).seconds, "$heldBack held back, at $at s: ${harness.core.debugState}")
            val due = slides.last { it <= harness.core.position().inWholeMicroseconds }
            assertEquals(due, harness.renderer!!.timestamps.last().micros, "$heldBack held back, at $at s: ${harness.renderer.timestamps}")
            harness.close()
        }
    }

    /** A film of slides may have one keyframe in all, so the decoder has to go on where it was (#1920). */
    @Test
    fun aSlideThatIsNoKeyframeShowsAfterALongOne() = runTest(timeout = 4.minutes) {
        val slides = List(4) { it * 60_000_000L }
        val media = MediaScript(durationUs = 200_000_000, videoTimestampsUs = slides, videoKeyframesUs = setOf(0L), videoPacketUs = 40_000)
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(205.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        assertEquals(slides, harness.renderer!!.timestamps.map { it.micros })
        assertTrue(harness.cuts().isEmpty(), "${harness.cuts()}")
        harness.close()
    }

    /** The file holds the sound of a place long before the slide that shows with it (#1921). */
    @Test
    fun aJumpInAFilmWithItsSoundFarAheadOfItsSlidesIsHeard() = runTest(timeout = 4.minutes) {
        val slides = List(12) { it * 40_000_000L }
        for (lead in listOf(90, 150)) for (mode in listOf(SeekMode.Precise, SeekMode.Keyframe)) for (at in listOf(20, 90, 130, 300)) {
            val media = MediaScript(
                durationUs = 480_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), videoPacketUs = 40_000,
                soundLeadUs = lead * 1_000_000L,
            )
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.seek(Pts(at * 1_000_000L), mode)
            harness.sink.recordsSamples = true
            harness.core.play()
            harness.run(6.seconds)
            val case = "$lead s ahead, $mode at $at s"
            val heard = harness.sink.recorded.toFloatArray().count { it != 0f }
            assertTrue(heard > 5 * 48_000, "$case: heard $heard frames, ${harness.core.debugState}")
            val due = slides.last { it <= harness.core.position().inWholeMicroseconds }
            assertEquals(due, harness.renderer!!.timestamps.last().micros, "$case: ${harness.renderer.timestamps}")
            harness.close()
        }
    }

    /** The index of a file often lists the pictures alone, so a seek by the sound reads all of it up to there (#1921). */
    @Test
    fun aJumpFarIntoAFilmOfSlidesFindsItsSoundByThePictures() = runTest(timeout = 4.minutes) {
        val slides = List(90) { it * 40_000_000L }
        for (mode in listOf(SeekMode.Precise, SeekMode.Keyframe)) for (at in listOf(1_000, 1_039, 3_000)) {
            val media = MediaScript(
                durationUs = 3_600_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), videoPacketUs = 40_000,
                soundLeadUs = 90_000_000,
            )
            val harness = CoreHarness(this, script = media)
            harness.openWithRenderer()
            harness.core.seek(Pts(at * 1_000_000L), mode)
            harness.sink.recordsSamples = true
            harness.core.play()
            harness.run(6.seconds)
            val heard = harness.sink.recorded.toFloatArray().count { it != 0f }
            assertTrue(heard > 5 * 48_000, "$mode at $at s: heard $heard frames, ${harness.core.debugState}")
            assertEquals(0, harness.source.soundSeeks, "$mode at $at s: ${harness.source.seekTargets}")
            harness.close()
        }
    }

    /** The look back for a line brings the reads back to the last slide, however far the sound is ahead of it (#1921). */
    @Test
    fun aFilmOfSlidesWithSubtitlesPlaysOnAfterAJump() = runTest(timeout = 4.minutes) {
        val slides = List(60) { it * 40_000_000L }
        val lines = List(480) { SubtitleCue.Text("line $it", (it * 5).seconds, (it * 5 + 4).seconds) }
        val media = MediaScript(
            durationUs = 2_400_000_000, videoTimestampsUs = slides, videoKeyframesUs = slides.toSet(), videoPacketUs = 40_000,
            soundLeadUs = 90_000_000, subtitleCues = lines,
        )
        val harness = CoreHarness(this, script = media)
        harness.openWithRenderer()
        harness.core.seek(Pts(1_003_000_000L), SeekMode.Precise)
        harness.sink.recordsSamples = true
        harness.core.play()
        harness.run(400.seconds)
        val heard = harness.sink.recorded.toFloatArray().count { it != 0f }
        assertTrue(heard > 398 * 48_000, "heard ${heard / 48_000} s, ${harness.core.debugState}")
        val shown = harness.renderer!!.timestamps.map { it.micros }.filter { it >= 1_000_000_000L }.distinct()
        assertEquals(slides.filter { it in 1_000_000_000L..1_400_000_000L }, shown)
        harness.close()
    }
}
