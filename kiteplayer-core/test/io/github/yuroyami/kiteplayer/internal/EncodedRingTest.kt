package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.AudioPlayback
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.ScriptedSink
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The queue of whole units between the engine and a passthrough device (#180, #1188). */
class EncodedRingTest {

    private val format = AudioFormat(48_000, 8, SampleFormat.S16)

    private class Buffer : EncodedSinkBuffer {
        var units = 0
        override val remainingBytes: Int = 64 * 1024
        override fun write(source: ByteArray, offset: Int, length: Int) {
            units++
        }
    }

    private fun EncodedRing.offerUnits(count: Int, frames: Int) =
        repeat(count) { check(offer(Pts(0), ByteArray(4), frames)) }

    private fun EncodedRing.take(maxUnits: Int): Int = Buffer().also { onRender(it, maxUnits, 0L) }.units

    @Test
    fun anEmptyQueueCountsOneUnderrunHoweverOftenItIsAsked() {
        val ring = EncodedRing(format, 1_000_000)
        ring.offerUnits(1, 1536)
        assertEquals(1, ring.take(1))
        repeat(200) { assertEquals(0, ring.take(1)) }
        assertEquals(1, ring.underruns, "one dry spell")
        ring.offerUnits(1, 1536)
        assertEquals(1, ring.take(1))
        repeat(200) { ring.take(1) }
        assertEquals(2, ring.underruns, "and the next one")
        ring.markEnding()
        repeat(200) { ring.take(1) }
        assertEquals(2, ring.underruns, "the end of the stream is no underrun")
    }

    @Test
    fun trueHdUnitsLeaveInWholeGroupsUntilTheEnd() {
        val ring = EncodedRing(format, 1_000_000, unitsPerWrite = 16)
        ring.offerUnits(15, 40)
        assertEquals(0, ring.take(16), "fifteen units wait for the sixteenth")
        ring.offerUnits(6, 40)
        assertEquals(16, ring.take(16))
        assertEquals(0, ring.take(16), "five wait")
        ring.markEnding()
        assertEquals(5, ring.take(16), "and go when nothing more comes")
    }

    /** One AC-3 unit is 32 ms, so about 31 of them pass in a second (#1188). */
    @Test
    fun aFullQueueIsAskedOnlyAFewTimesForEachUnit() = runTest {
        var now = 0L
        val sink = ScriptedSink().also { it.passthroughEncodings = setOf(AudioEncoding.Ac3) }
        val playback = AudioPlayback(sink, object : MonotonicClock {
            override fun nanos(): Long = now
        })
        val ac3 = EncodedAudioFormat(AudioEncoding.Ac3, 48_000, 6, "ac3")
        playback.passthrough = ac3
        playback.open(AudioFormat(48_000, 6, SampleFormat.S16))
        playback.play()
        var waits = 0
        var unit = 0
        while (now < 2_000_000_000L) {
            val sent = playback.submitEncoded(Pts(unit * 32_000L), ByteArray(16), 1536, { false }) { wait ->
                if (now >= 1_000_000_000L) waits++
                val until = now + wait.inWholeNanoseconds
                while (now < until) {
                    now += 1_000_000L
                    sink.pump(now)
                }
            }
            check(sent)
            unit++
        }
        assertTrue(waits in 1..45, "$waits waits in one second")
        playback.close()
    }

    /** A file says how long a unit plays, so a unit of one frame could queue without an end. */
    @Test
    fun theQueueIsFullByItsBytesToo() {
        val ring = EncodedRing(format, 1_000_000)
        var taken = 0
        while (taken < 1_000 && ring.offer(Pts(0), ByteArray(64 * 1024), 1)) taken++
        assertEquals(128, taken)
        assertEquals(1, ring.take(1))
        assertTrue(ring.offer(Pts(0), ByteArray(64 * 1024), 1), "a unit that left makes room")
        ring.flush()
        assertTrue(ring.offer(Pts(0), ByteArray(9 shl 20), 1), "an empty queue takes any unit")
    }
}
