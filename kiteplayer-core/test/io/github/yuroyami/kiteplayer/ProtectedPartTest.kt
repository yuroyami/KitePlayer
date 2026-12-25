package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An item that starts clear plays its clear part to the end, and only then fails (#1522). */
class ProtectedPartTest {

    private val error = PlaybackError.DrmUnsupported("scripted://media", "Widevine")
    private val script = MediaScript(durationUs = 3_000_000, hasVideo = false, protectedPart = ProtectedPart(3.seconds, error))
    private val framesInAll = framesOf(script)

    private fun framesOf(script: MediaScript): Long {
        val buffers = (script.durationUs + script.audioBufferDurationUs - 1) / script.audioBufferDurationUs
        return buffers * script.audioBufferFrames
    }

    private suspend fun CoreHarness.runUntil(limit: Duration, condition: () -> Boolean): Boolean {
        var waited = Duration.ZERO
        while (!condition()) {
            if (waited >= limit) return false
            run(5.milliseconds)
            waited += 5.milliseconds
        }
        return true
    }

    private val CoreHarness.now get() = core.snapshots.value

    @Test
    fun theClearPartPlaysToItsEndAndThenTheItemFails() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.core.open(MediaItem("scripted://media"))
        assertEquals(3.seconds, harness.now.protectedFrom, "the app hears of it at the open")
        assertEquals(null, harness.now.error)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Failed }, "${harness.now.status}")
        assertEquals(error, harness.now.error)
        assertEquals(framesInAll, harness.sink.framesPlayed, "every sample of the clear part was heard")
        assertTrue(harness.events.none { it is PlayerEvent.Ended }, "the item did not end")
        harness.close()
        assertEquals(0, harness.ledger.liveCount, "nothing leaked")
    }

    /** A live stream learns of the protected part only when it is listed. */
    @Test
    fun aPartWithNoKnownStartFailsTheItemToo() = runTest {
        val unknown = MediaScript(durationUs = script.durationUs, hasVideo = false, protectedPart = ProtectedPart(null, error))
        val harness = CoreHarness(this, script = unknown)
        harness.core.open(MediaItem("scripted://media"))
        assertEquals(null, harness.now.protectedFrom)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Failed }, "${harness.now.status}")
        assertEquals(error, harness.now.error)
        assertEquals(framesInAll, harness.sink.framesPlayed)
        harness.close()
    }

    @Test
    fun aSeekBackInsideTheClearPartPlaysOn() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.core.open(MediaItem("scripted://media"))
        harness.core.play()
        // The source has read to its end by now.
        harness.run(2.seconds)
        harness.core.seek(Pts(500_000), SeekMode.Precise)
        harness.run(500.milliseconds)
        assertEquals(PlaybackStatus.Playing, harness.now.status)
        assertTrue(harness.core.position() in 700.milliseconds..1000.milliseconds, "${harness.core.position()}")
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Failed })
        harness.close()
    }

    @Test
    fun aRepeatedItemFailsAtTheProtectedPart() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.core.open(MediaItem("scripted://media"))
        harness.core.setLoop(LoopMode.One)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Failed })
        assertEquals(error, harness.now.error)
        assertEquals(framesInAll, harness.sink.framesPlayed)
        harness.close()
    }

    /** The queue treats it as any item that fails: the next one opens fresh, never joined to the clear part. */
    @Test
    fun aQueueNeverJoinsTheNextItemToTheClearPart() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = script.durationUs, hasVideo = false))
        harness.backend.scriptFor = { if (it.uri == "scripted://first") script else null }
        harness.core.openQueue(listOf(MediaItem("scripted://first"), MediaItem("scripted://second")), 0)
        harness.core.play()
        assertTrue(
            harness.runUntil(6.seconds) {
                assertEquals(null, harness.now.preloadedIndex)
                harness.now.status == PlaybackStatus.Failed || harness.now.queueIndex == 1
            },
        )
        assertEquals(framesInAll, harness.sink.framesPlayed)
        harness.close()
    }

    @Test
    fun aClipThatEndsBeforeTheProtectedPartEnds() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.core.open(MediaItem("scripted://media", clip = MediaClip(1.seconds, 2.seconds)))
        assertEquals(null, harness.now.protectedFrom)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Ended }, "${harness.now.status}")
        harness.close()
    }

    @Test
    fun aClipThatReachesTheProtectedPartCountsFromItsOwnStart() = runTest {
        val harness = CoreHarness(this, script = script)
        harness.core.open(MediaItem("scripted://media", clip = MediaClip(1.seconds)))
        assertEquals(2.seconds, harness.now.protectedFrom)
        harness.core.play()
        assertTrue(harness.runUntil(6.seconds) { harness.now.status == PlaybackStatus.Failed }, "${harness.now.status}")
        harness.close()
    }
}
