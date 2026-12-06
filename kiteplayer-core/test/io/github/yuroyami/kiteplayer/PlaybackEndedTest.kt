package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The renderer is told when playback ended and the last picture stays, so it can give back what it
 * asked of the display (#598). It is told once, and not on a pause, between queue items or on stop.
 */
class PlaybackEndedTest {

    private val film = MediaScript(durationUs = 2_000_000)

    private val CoreHarness.screen: RecordingRenderer get() = checkNotNull(renderer)

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(5.milliseconds)
            waited += 5.milliseconds
        }
        return true
    }

    private suspend fun CoreHarness.runToEnd() =
        assertTrue(runUntil(6.seconds) { core.snapshots.value.status == PlaybackStatus.Ended }, "the item ends")

    private fun TestScope.harness(): CoreHarness = CoreHarness(this, script = film)

    @Test
    fun anEndedFilmTellsTheRendererOnce() = runTest {
        val harness = harness()
        harness.openWithRenderer("scripted://film")
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.runToEnd()
        harness.run(1.seconds)
        assertEquals(listOf("playbackEnded"), harness.screen.pictureCalls)
        assertTrue(harness.screen.showsPicture, "the last picture stays")
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aPauseDoesNotTellTheRenderer() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 12_000_000))
        harness.openWithRenderer()
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.run(500.milliseconds)
        harness.core.pause()
        harness.run(1.seconds)
        assertEquals(emptyList(), harness.screen.pictureCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aQueueTellsTheRendererOnlyAfterItsLastItem() = runTest {
        val harness = harness()
        harness.attachRenderer()
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.openQueue(listOf(MediaItem("scripted://first"), MediaItem("scripted://second")), 0)
        harness.core.play()
        assertTrue(harness.runUntil(5.seconds) { harness.core.snapshots.value.queueIndex == 1 }, "the queue moved on")
        assertEquals(emptyList(), harness.screen.pictureCalls, "nothing between the items")
        harness.runToEnd()
        harness.run(500.milliseconds)
        assertEquals(listOf("playbackEnded"), harness.screen.pictureCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aStopClearsThePictureAndDoesNotTellTheEnd() = runTest {
        val harness = harness()
        harness.openWithRenderer("scripted://film")
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.run(500.milliseconds)
        harness.core.stop()
        harness.run(500.milliseconds)
        assertEquals(listOf("clearPicture"), harness.screen.pictureCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aFilmPlayedAgainAfterItsEndTellsTheRendererAgain() = runTest {
        val harness = harness()
        harness.openWithRenderer("scripted://film")
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.runToEnd()
        harness.core.seek(Pts(0), SeekMode.Precise)
        harness.core.play()
        assertTrue(harness.runUntil(2.seconds) { harness.core.snapshots.value.status == PlaybackStatus.Playing }, "it plays again")
        harness.runToEnd()
        harness.run(200.milliseconds)
        assertEquals(listOf("playbackEnded", "playbackEnded"), harness.screen.pictureCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aFailureThatKeepsThePictureTellsTheRenderer() = runTest {
        val harness = CoreHarness(this, publishesSinkEvents = true)
        harness.openWithRenderer()
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.run(200.milliseconds)
        harness.sink.publish(AudioSinkEvent.Failed(PlaybackError.AudioDeviceUnavailable("usb-dac", "gone")))
        harness.run(200.milliseconds)
        assertEquals(PlaybackStatus.Failed, harness.core.snapshots.value.status)
        assertTrue(harness.screen.showsPicture, "the last picture stays: ${harness.screen.pictureCalls}")
        assertEquals(listOf("playbackEnded"), harness.screen.pictureCalls)
        harness.close()
    }

    @Test
    fun aFailureThatClearsThePictureDoesNotTellTheEnd() = runTest {
        val harness = harness()
        harness.openWithRenderer("scripted://film")
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.core.play()
        harness.runToEnd()
        harness.backend.openFailure = IllegalStateException("the server answered 404")
        val _ = runCatching { harness.core.open(MediaItem("scripted://missing")) }
        harness.run(200.milliseconds)
        assertEquals(PlaybackStatus.Failed, harness.core.snapshots.value.status)
        assertEquals(listOf("playbackEnded", "clearPicture"), harness.screen.pictureCalls)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }

    @Test
    fun aRendererThatThrowsAtTheEndIsWarnedAbout() = runTest {
        val harness = harness()
        harness.openWithRenderer("scripted://film")
        harness.screen.pictureCalls.clear() // attaching while nothing plays clears (#530)
        harness.screen.endedFailure = IllegalStateException("no surface")
        harness.core.play()
        harness.runToEnd()
        harness.run(200.milliseconds)
        val warnings = harness.core.warningHistory().map { it.warning }.filterIsInstance<PlaybackWarning.RendererFailed>()
        assertTrue(warnings.any { "playbackEnded" in it.detail }, "warned: $warnings")
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status)
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
    }
}
