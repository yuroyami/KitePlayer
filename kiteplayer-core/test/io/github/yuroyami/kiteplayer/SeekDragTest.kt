package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.SeekResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * A viewer drags the seek bar: for 4 seconds a request comes every 16 ms and moves on by 32 ms of film.
 * Pictures come while the finger moves, and a slow player does not run behind the finger (#1854).
 */
class SeekDragTest {

    private val film = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 2_000_000)

    /** The bar rests here at the end, on a picture and not on a keyframe. */
    private val rest = 5.seconds + 32.milliseconds * REQUESTS

    private class Answer(val result: SeekResult, val after: Duration)

    private class Drag(val pictures: Int, val answers: List<Answer>, val heard: Duration) {
        val perSecond: Double get() = pictures / 4.0
        val last: Answer get() = answers.last()
    }

    /** One drag with a decoder that takes [keyframe] for a keyframe and [other] for each other picture. */
    private suspend fun TestScope.drag(mode: SeekMode, keyframe: Duration, other: Duration, playing: Boolean = false, requests: Int = REQUESTS, seek: Duration = Duration.ZERO): Drag {
        val faults = FaultPlan().also {
            it.seekDelay = seek
            it.videoDecodeSendDelay = other
            it.videoKeyframeSendDelay = keyframe - other
        }
        val harness = CoreHarness(this, script = film, faults = faults)
        val player = KitePlayer(harness.core)
        harness.openWithRenderer()
        if (playing) player.play()
        harness.run(500.milliseconds)
        val renderer = harness.renderer!!
        val shown = renderer.count
        harness.sink.recordsSamples = true
        val answers = List(requests) { index ->
            val to = 5.seconds + 32.milliseconds * (index + 1)
            val asked = harness.scheduler.currentTime
            val answer = async { Answer(harness.core.seek(Pts(to.inWholeMicroseconds), mode), (harness.scheduler.currentTime - asked).milliseconds) }
            harness.run(16.milliseconds)
            if (!answer.isCompleted) assertEquals(to, player.position(), "the bar stays at the finger")
            answer
        }
        val pictures = renderer.count - shown
        val heard = (harness.sink.recorded.size / 48).milliseconds
        val answered = answers.awaitAll()
        assertNull(harness.core.snapshots.value.error)
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "every picture and packet is closed")
        return Drag(pictures, answered, heard)
    }

    private fun assertLandsAtRest(drag: Drag, mode: SeekMode, within: Duration) {
        val at = assertIs<SeekResult.Applied>(drag.last.result, "$mode: the last request lands").landedAt.micros
        if (mode == SeekMode.Keyframe) {
            assertEquals(12_000_000L, at, "$mode: on the keyframe before it")
        } else {
            assertTrue(at in rest.inWholeMicroseconds - 1_000..rest.inWholeMicroseconds + 40_000, "$mode: landed at $at us")
        }
        assertTrue(drag.last.after <= within, "$mode: the last request took ${drag.last.after}")
    }

    @Test
    fun aDragShowsAPictureForNearlyEveryKeyframeThatTheDecoderCanMake() = runTest {
        for (mode in listOf(SeekMode.Keyframe, SeekMode.KeyframeThenRefine)) {
            val drag = drag(mode, keyframe = 30.milliseconds, other = 3.milliseconds)
            assertTrue(drag.perSecond >= 20, "$mode: ${drag.perSecond} pictures a second")
            assertLandsAtRest(drag, mode, within = 200.milliseconds)
        }
    }

    @Test
    fun aPreciseDragShowsItsLandings() = runTest {
        // About 25 pictures from the keyframe to the target, so a landing takes about 100 ms.
        val drag = drag(SeekMode.Precise, keyframe = 4.milliseconds, other = 4.milliseconds)
        assertTrue(drag.perSecond >= 5, "${drag.perSecond} pictures a second")
        assertLandsAtRest(drag, SeekMode.Precise, within = 300.milliseconds)
    }

    /** Slow phones ran seconds behind the finger. No request waits behind more than the one that runs. */
    @Test
    fun aSlowDecoderStaysOneSeekBehindTheFinger() = runTest {
        val seek = 800.milliseconds
        val drag = drag(SeekMode.Keyframe, keyframe = seek, other = 5.milliseconds)
        val slowest = drag.answers.maxOf { it.after }
        assertTrue(slowest <= seek * 2 + 200.milliseconds, "a request waited $slowest for its answer")
        // The seek that runs when the finger rests may finish its picture first.
        assertLandsAtRest(drag, SeekMode.Keyframe, within = seek * 2 + 200.milliseconds)
        // Every seek gave way after 300 ms once, and the drag showed nothing (#1902).
        assertTrue(drag.pictures >= 3, "the drag showed ${drag.pictures} pictures")
    }

    /** The time of the source's own seek counts too. Without it each picture took the longer limit away. */
    @Test
    fun aDragOverAFileOnASlowShareKeepsShowingPictures() = runTest {
        val drag = drag(SeekMode.Keyframe, keyframe = 5.milliseconds, other = 3.milliseconds, requests = 2 * REQUESTS, seek = 700.milliseconds)
        assertTrue(drag.pictures >= 8, "the drag showed ${drag.pictures} pictures in 8 seconds")
    }

    /** One picture in time brings the usual limit back, so a seek that never ends gives way after 300 ms again. */
    @Test
    fun aDecoderThatIsFastAgainGivesWayAsEarlyAsBefore() = runTest {
        val faults = FaultPlan()
        val harness = CoreHarness(this, script = film, faults = faults)
        harness.openWithRenderer()
        faults.videoKeyframeSendDelay = 800.milliseconds
        repeat(4) {
            harness.core.seekLater(Pts(4_000_000L + it * 4_000_000L), SeekMode.Keyframe)
            harness.run(100.milliseconds)
        }
        harness.run(5.seconds)
        faults.videoKeyframeSendDelay = 5.milliseconds
        harness.core.seek(Pts(30_000_000), SeekMode.Keyframe)
        faults.videoKeyframeSendDelay = 10.seconds
        val first = async { harness.core.seek(Pts(40_000_000), SeekMode.Keyframe) }
        harness.run(50.milliseconds)
        harness.core.seekLater(Pts(50_000_000), SeekMode.Keyframe)
        harness.run(400.milliseconds)
        assertTrue(first.isCompleted, "the seek went on past 300 ms")
        faults.videoKeyframeSendDelay = Duration.ZERO
        harness.close()
    }

    /**
     * No precise landing fits its turn here, where one takes up to 3.7 seconds. The drag shows the
     * pictures on the way to the targets.
     */
    @Test
    fun aPreciseDragThatNeverLandsStillShowsPictures() = runTest {
        val drag = drag(SeekMode.Precise, keyframe = 60.milliseconds, other = 60.milliseconds)
        assertLandsAtRest(drag, SeekMode.Precise, within = 2.seconds)
        assertTrue(drag.pictures >= 3, "the drag showed ${drag.pictures} pictures")
    }

    /**
     * The same decoder, with a drag that ends while a long landing runs. That landing gives way to the
     * last request, which needs 0.84 seconds itself. Run to its end, it kept the last request for 3.
     */
    @Test
    fun aLongLandingGivesWayWhenTheDragEnds() = runTest {
        val drag = drag(SeekMode.Precise, keyframe = 60.milliseconds, other = 60.milliseconds, requests = 295)
        assertIs<SeekResult.Applied>(drag.last.result)
        assertTrue(drag.last.after <= 1_200.milliseconds, "the last request took ${drag.last.after}")
    }

    @Test
    fun aDragWhilePlayingIsQuiet() = runTest(timeout = 4.minutes) {
        for (mode in SeekMode.entries) {
            val drag = drag(mode, keyframe = 13.milliseconds, other = 13.milliseconds, playing = true)
            assertTrue(drag.heard <= 30.milliseconds, "$mode: ${drag.heard} of sound was heard in the drag")
        }
    }

    @Test
    fun aDragOverKeyframesShowsAPictureForNearlyEverySeek() = runTest {
        val shown = picturesOfADrag(SeekMode.Keyframe, decode = 40)
        assertTrue(shown >= 20, "a decoder that needs 40 ms for a picture showed $shown in two seconds")
    }

    @Test
    fun aDragWithTheRefiningModeShowsItsKeyframes() = runTest {
        val shown = picturesOfADrag(SeekMode.KeyframeThenRefine, decode = 40)
        assertTrue(shown >= 20, "a decoder that needs 40 ms for a picture showed $shown in two seconds")
    }

    @Test
    fun aPreciseDragShowsPicturesOnTheWayToAFarTarget() = runTest {
        // The keyframes are eight seconds apart, so the decoder needs seconds for most targets.
        val shown = picturesOfADrag(SeekMode.Precise, decode = 40)
        assertTrue(shown >= 4, "the picture stood still: $shown in two seconds")
    }

    @Test
    fun aPreciseSeekThatGaveWayIsAnsweredAsSuperseded() = runTest {
        val harness = harness(decode = 40)
        val before = harness.renderer?.count ?: 0
        val first = async { harness.core.seek(Pts(7_000_000), SeekMode.Precise) }
        harness.run(50.milliseconds)
        harness.core.seekLater(Pts(15_000_000), SeekMode.Precise)
        harness.run(700.milliseconds)
        assertTrue(first.isCompleted, "the older seek went on past its time")
        assertIs<SeekResult.Superseded>(first.await())
        assertEquals(1, (harness.renderer?.count ?: 0) - before, "the older seek shows one picture and gives way")
        harness.run(10.seconds)
        assertTrue(harness.renderer!!.presentations.last().pts.micros >= 15_000_000, "the last request lands exactly")
        harness.close()
    }

    private suspend fun TestScope.harness(decode: Int): CoreHarness {
        val faults = FaultPlan()
        val script = MediaScript(durationUs = 60_000_000, keyframeIntervalUs = 8_000_000)
        val harness = CoreHarness(this, script = script, faults = faults)
        harness.openWithRenderer()
        faults.videoDecodeSendDelay = decode.milliseconds
        return harness
    }

    /** The pictures that a paused player shows in a drag of two seconds. */
    private suspend fun TestScope.picturesOfADrag(mode: SeekMode, decode: Int): Int {
        val harness = harness(decode)
        val before = harness.renderer?.count ?: 0
        var target = 5_000_000L
        repeat(125) {
            target += 160_000
            harness.core.seekLater(Pts(target), mode)
            harness.run(16.milliseconds)
        }
        val shown = (harness.renderer?.count ?: 0) - before
        harness.run(15.seconds)
        if (mode != SeekMode.Keyframe) {
            val last = harness.renderer!!.presentations.last().pts.micros
            assertTrue(last in target..target + 40_000, "the drag ended at $target and the picture is of $last")
        }
        harness.close()
        return shown
    }

    /** Sixty requests a second pile up behind a slow seek. They are one place to go to, the newest. */
    @Test
    fun aThousandRequestsBehindARunningSeekFoldIntoOne() = runTest {
        val harness = harness(decode = 5)
        val sought = harness.backend.sessions.last().scriptedSource.seekTargets
        harness.core.seekLater(Pts(5_000_000), SeekMode.Keyframe)
        harness.run(1.milliseconds)
        val before = sought.size
        repeat(1_000) { harness.core.seekLater(Pts(6_000_000L + it * 32_000L), SeekMode.Keyframe) }
        harness.run(5.seconds)
        assertTrue(sought.size - before <= 2, "${sought.size - before} seeks ran for the burst: ${sought.drop(before)}")
        assertEquals(37_968_000L, sought.last(), "the newest request is the one that runs")
        harness.close()
    }

    private companion object {
        const val REQUESTS = 250
    }
}
