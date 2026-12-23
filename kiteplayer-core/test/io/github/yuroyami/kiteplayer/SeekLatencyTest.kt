@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * How long a seek takes when the media work is free.
 *
 * The scripted decoder decodes in zero time and the container seek is instant, so everything this
 * measures is the engine's own signalling: how fast the workers park, and how fast the actor
 * notices the landed frame. Measured on real media before this test existed: a paused keyframe
 * seek cost about 200 ms with 0 ms of it in the container, because five idle workers were parked
 * ONE AFTER ANOTHER, each sleeping out its own 50 ms nap before it saw the request, and the landing
 * was then observed at a 50 ms sampling interval rather than when the frame arrived.
 *
 * The budget is no nap at all. The request goes to every worker before any acknowledgement is
 * awaited, an idle worker WAKES on the request instead of sleeping out its own poll, and the
 * landing and the first present wake the actor when they happen. 15 ms of virtual time leaves
 * room for the handshakes and nothing else.
 */
class SeekLatencyTest {

    @Test
    fun `a paused seek waits for no worker nap at all`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        // Paused on purpose: an idle pipeline is the seek-bar case, and the slowest. Every worker
        // is asleep in its own poll when the request arrives.
        harness.run(500.milliseconds)

        val before = harness.scheduler.currentTime
        harness.core.seek(Pts.ofDuration(2.seconds), SeekMode.Precise)
        val elapsed = harness.scheduler.currentTime - before

        assertTrue(
            elapsed <= 15,
            "a paused precise seek with instant media took ${elapsed}ms of virtual time; " +
                "the engine's own signalling is the only thing that can cost this much",
        )
        harness.close()
    }

    @Test
    fun `a seek while playing meets the same budget`() = runTest {
        val harness = CoreHarness(this)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(500.milliseconds)

        val before = harness.scheduler.currentTime
        harness.core.seek(Pts.ofDuration(2.seconds), SeekMode.Precise)
        val elapsed = harness.scheduler.currentTime - before

        assertTrue(
            elapsed <= 15,
            "a playing precise seek with instant media took ${elapsed}ms of virtual time",
        )
        harness.close()
    }

    /** The open's own picture, then the pictures of an exact seek whose decoder needs about a second (#1101). */
    private suspend fun TestScope.slowExactSeek(playing: Boolean, drops: FrameDropPolicy = PlayerConfig().frameDrop): List<Long> {
        val faults = FaultPlan()
        val harness = CoreHarness(
            this,
            script = MediaScript(durationUs = 20_000_000, keyframeIntervalUs = 2_000_000),
            faults = faults,
            config = PlayerConfig(frameDrop = drops),
        )
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        if (playing) harness.core.play()
        harness.run(200.milliseconds)
        faults.videoDecodeReceiveDelay = 20.milliseconds
        val before = harness.renderer!!.timestamps.size
        harness.core.seek(Pts(3_960_000), SeekMode.Precise)
        harness.run(2.seconds)
        harness.close()
        return harness.renderer!!.timestamps.drop(before).map { it.micros }
    }

    @Test
    fun anExactSeekThatDecodesForLongShowsNoEarlierPicture() = runTest {
        assertEquals(listOf(3_960_000L), slowExactSeek(playing = false), "paused, the picture is the one asked for")
    }

    @Test
    fun anExactSeekThatDecodesForLongShowsNoEarlierPictureWhenLateOnesAreSkipped() = runTest {
        assertEquals(listOf(3_960_000L), slowExactSeek(playing = false, drops = FrameDropPolicy.LateAndDecode))
    }

    @Test
    fun aPlayingExactSeekThatDecodesForLongShowsNoEarlierPicture() = runTest {
        val shown = slowExactSeek(playing = true)
        assertTrue(shown.isNotEmpty() && shown.all { it >= 3_960_000L }, "the screen ran through ${shown.take(5)}")
    }

    /** A decoder that gives nothing for longer than the grace leaves the answer to the sound, and the limit stands (#1101). */
    @Test
    fun aPictureThatComesLongAfterTheSoundIsStillTheOneAskedFor() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000, keyframeIntervalUs = 200_000), faults = faults)
        harness.openWithRenderer()
        harness.core.play()
        harness.run(200.milliseconds)
        faults.videoDecodeReceiveDelay = 700.milliseconds
        val before = harness.renderer!!.timestamps.size
        harness.core.seek(Pts(3_960_000), SeekMode.Precise)
        harness.run(5.seconds)
        val shown = harness.renderer!!.timestamps.drop(before).map { it.micros }
        assertTrue(shown.all { it >= 3_960_000L }, "the screen ran through ${shown.take(5)}")
        harness.close()
    }

    /** A far keyframe on a link no faster than the stream takes longer than ten seconds to read (#1128). */
    @Test
    fun anExactSeekThatStillReceivesDataIsWaitedFor() = runTest {
        val script = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 10_000_000, readDelayUs = 20_000)
        val harness = CoreHarness(this, script = script)
        harness.openWithRenderer("https://example.test/film.mkv")
        harness.run(500.milliseconds)
        val before = harness.renderer!!.timestamps.size
        assertIs<SeekResult.Applied>(harness.core.seek(Pts(29_800_000), SeekMode.Precise))
        harness.core.play()
        harness.run(2.seconds)
        val shown = harness.renderer!!.timestamps.drop(before).map { it.micros }
        assertTrue(shown.isNotEmpty() && shown.all { it >= 29_800_000L }, "the screen ran through ${shown.take(5)}")
        harness.close()
    }

    /** Slides that each stay for five seconds (#1126). */
    private fun slides(hasAudio: Boolean = true): MediaScript {
        val times = listOf(0L, 5_000_000L, 10_000_000L, 15_000_000L)
        return MediaScript(durationUs = 20_000_000, videoTimestampsUs = times, videoKeyframesUs = times.toSet(), hasAudio = hasAudio)
    }

    @Test
    fun anExactSeekIntoASlideShowsThatSlide() = runTest {
        val harness = CoreHarness(this, script = slides())
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        harness.core.seek(Pts(7_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(5_000_000L, harness.renderer!!.timestamps.last().micros)
        assertEquals(7.seconds, harness.core.position(), "the position is the one asked for")
        harness.close()
    }

    @Test
    fun anExactSeekPastTheLastSlideShowsTheLastSlide() = runTest {
        val harness = CoreHarness(this, script = slides())
        harness.openWithRenderer()
        harness.run(200.milliseconds)
        harness.core.seek(Pts(19_000_000), SeekMode.Precise)
        harness.run(1.seconds)
        assertEquals(15_000_000L, harness.renderer!!.timestamps.last().micros)
        harness.close()
    }

    @Test
    fun aPlayingSeekIntoASlideShowsTheNextOneOnTime() = runTest {
        for (sound in listOf(true, false)) {
            val harness = CoreHarness(this, script = slides(hasAudio = sound))
            harness.openWithRenderer()
            harness.core.play()
            harness.run(500.milliseconds)
            harness.core.seek(Pts(7_000_000), SeekMode.Precise)
            harness.run(2.seconds)
            assertEquals(5_000_000L, harness.renderer!!.timestamps.last().micros, "with sound $sound, at ${harness.core.position()}")
            assertTrue(harness.core.position() in 8.seconds..9_500.milliseconds, "with sound $sound, the position is ${harness.core.position()}")
            harness.run(2.seconds)
            assertEquals(10_000_000L, harness.renderer!!.timestamps.last().micros, "with sound $sound, at ${harness.core.position()}")
            harness.close()
        }
    }

    /** An item opens at its start position in one move, and shows nothing from before it (#1133). */
    @Test
    fun aStartPositionShowsNothingFromBeforeIt() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 2_000_000))
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://film", startPosition = 13_480.milliseconds))
        harness.run(3.seconds)
        val shown = harness.renderer!!.timestamps.map { it.micros }
        assertEquals(listOf(13_480_000L), shown)
        assertEquals(1, harness.source.seekTargets.size, "the source moves once")
        assertEquals(13_480.milliseconds, harness.core.position())
        harness.close()
    }
}
