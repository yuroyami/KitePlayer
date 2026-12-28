package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.DeviceMemory
import io.github.yuroyami.kiteplayer.internal.MemoryBudget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** What the player gives back when the system runs out of memory (#1696). */
class MemoryWarningTest {
    private class Phone(override val isSmall: Boolean = false) : DeviceMemory {
        val listeners = mutableListOf<() -> Unit>()
        override fun watch(onLow: () -> Unit): AutoCloseable {
            listeners += onLow
            return AutoCloseable { listeners -= onLow }
        }
    }

    private suspend fun TestScope.film(phone: Phone, config: PlayerConfig = PlayerConfig(), warn: Boolean): CoreHarness {
        val harness = CoreHarness(this, config = config, script = MediaScript(durationUs = 60_000_000), deviceMemory = phone)
        harness.sink.recordsSamples = true
        harness.openWithRenderer("film.mkv")
        harness.core.play()
        harness.run(8.seconds)
        if (warn) phone.listeners.toList().forEach { it() }
        return harness
    }

    @Test
    fun aWarningGivesTheReadAheadBackAndPlaybackGoesOnWithoutAGap() = runTest {
        val phone = Phone()
        val harness = film(phone, warn = false)
        val before = harness.core.progress.value.bufferedAhead
        assertTrue(before > 20.seconds, "$before")
        phone.listeners.single()()
        harness.run(1.seconds)
        val after = harness.core.progress.value.bufferedAhead
        assertTrue(after < 7.seconds, "$after")
        assertTrue(Regex("givenBack=[1-9][0-9]*B in 1 times low=true").containsMatchIn(harness.core.diagnosticsDump(redactPaths = true)))
        harness.run(20.seconds)
        assertTrue(harness.core.progress.value.bufferedAhead < 7.seconds)
        assertEquals(PlaybackStatus.Playing, harness.core.snapshots.value.status)

        // A minute later it reads as far ahead as before, and the film ends.
        harness.run(25.seconds)
        harness.run(10.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status, "${harness.core.snapshots.value}")
        val heard = harness.sink.recorded.toFloatArray()
        val shown = harness.renderer!!.timestamps
        assertEquals(shown.distinct().sorted(), shown.toList())
        harness.close()
        assertEquals(0, harness.ledger.liveCount)
        assertTrue(phone.listeners.isEmpty())

        val calm = film(Phone(), warn = false)
        calm.run(56.seconds)
        assertTrue(calm.sink.recorded.toFloatArray().contentEquals(heard))
        assertEquals(calm.renderer!!.timestamps.toList(), shown.toList())
        calm.close()
    }

    @Test
    fun theReadAheadGrowsBackAfterAMinute() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 200_000_000))
        harness.openWithRenderer("film.mkv")
        harness.core.play()
        harness.run(5.seconds)
        KitePlayer(harness.core).releaseMemory()
        harness.run(50.seconds)
        assertTrue(harness.core.progress.value.bufferedAhead < 7.seconds)
        harness.run(20.seconds)
        assertTrue(harness.core.progress.value.bufferedAhead > 20.seconds)
        harness.close()
    }

    @Test
    fun aWarningAfterTheReadsReachedTheEndPlaysToTheEnd() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.openWithRenderer("film.mkv")
        harness.core.play()
        harness.run(4.seconds)
        harness.core.giveBackMemory()
        harness.run(18.seconds)
        assertEquals(PlaybackStatus.Ended, harness.core.snapshots.value.status, "${harness.core.snapshots.value}")
        val shown = harness.renderer!!.timestamps.toList()
        assertEquals(shown.distinct().sorted(), shown)
        assertTrue(shown.last().micros > 19_900_000L, "${shown.last()}")
        harness.close()
    }

    @Test
    fun aFilmThatCannotBeSoughtKeepsItsPackets() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, seekable = false))
        harness.openWithRenderer("film.mkv")
        harness.core.play()
        harness.run(4.seconds)
        harness.core.giveBackMemory()
        harness.run(1.seconds)
        assertTrue(harness.core.progress.value.bufferedAhead > 20.seconds)
        harness.close()
    }

    @Test
    fun theSwitchTurnsItOff() = runTest {
        val phone = Phone()
        val harness = film(phone, PlayerConfig(savesMemory = false), warn = true)
        assertTrue(phone.listeners.isEmpty())
        harness.core.reconfigure { savesMemory = true }
        harness.run(1.seconds)
        assertEquals(1, phone.listeners.size)
        harness.close()
    }

    @Test
    fun aSmallDeviceHoldsLessUnlessTheAppSaysHowMuch() {
        val usual = BufferPolicy()
        val small = MemoryBudget(small = true, usual, IoCachePolicy())
        assertEquals(12L shl 20, small.packetBytes)
        assertEquals(8L shl 20, small.ioCache.forwardWindowBytes)
        assertEquals(24L shl 20, small.ioCache.wholeFileBytes)
        val own = MemoryBudget(small = true, usual.copy(totalBytes = 50_000_000), IoCachePolicy(forwardWindowBytes = 20_000_000, wholeFileBytes = 0))
        assertEquals(50_000_000, own.packetBytes)
        assertEquals(20_000_000, own.ioCache.forwardWindowBytes)
        assertEquals(0, own.ioCache.wholeFileBytes)
        assertEquals(usual.totalBytes, MemoryBudget(small = false, usual, IoCachePolicy()).packetBytes)
    }
}
