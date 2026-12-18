package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioEncoding
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedRenderCallback
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Passthrough on Android (#180): a compressed track opens through its own driver, its writer hands
 * whole units to the track, and every lifecycle call reaches that track instead of a PCM one.
 */
class AudioTrackPassthroughTest {

    private val ac3 = EncodedAudioFormat(AudioEncoding.Ac3, 48_000, 6, "ac3")

    private class Driver : EncodedTrackDriver {
        val calls = ConcurrentLinkedQueue<String>()
        val written = ConcurrentLinkedQueue<ByteArray>()
        override fun onWriterThreadStart() = Unit
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun stop() { calls += "stop" }
        override fun flush() { calls += "flush" }
        override fun release() { calls += "release" }
        override fun setVolume(gain: Float) { calls += "volume $gain" }
        override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
            written += bytes.copyOfRange(offset, offset + length)
            Thread.sleep(2)
            return length
        }
        override fun playbackHeadPosition(): Int = 0
        override fun timestamp(): DriverTimestamp? = null
    }

    private object Clock : MonotonicClock {
        override fun nanos(): Long = 0L
    }

    private fun sink(driver: Driver, supported: Set<AudioEncoding> = setOf(AudioEncoding.Ac3)) = AudioTrackSink(
        driverFactory = { _: AudioFormat, _: AudioContent -> error("no PCM track in this test") },
        clock = Clock,
        routeGaps = HashMap(),
        probe = null,
        encodedFactory = { _, _ -> driver },
        passthroughCheck = { it.encoding in supported },
    )

    /** Hands out units labelled 0, 1, 2 and so on, 1536 frames each. */
    private class Units : EncodedRenderCallback {
        var next = 0
        override fun onRender(
            destination: io.github.yuroyami.kiteplayer.spi.EncodedSinkBuffer,
            maxUnits: Int,
            startNanos: Long,
        ): Int {
            destination.write(byteArrayOf(0x0B, 0x77, next.toByte()), 0, 3)
            next++
            return 1536
        }
    }

    @Test
    fun theSinkAnswersWhatTheRouteTakes() {
        val sink = sink(Driver())
        assertTrue(sink.supportsPassthrough(ac3))
        assertFalse(sink.supportsPassthrough(ac3.copy(encoding = AudioEncoding.Dts)))
    }

    @Test
    fun wholeUnitsReachTheTrackInOrderAndTheStateSaysPassthrough() = runBlocking {
        val driver = Driver()
        val sink = sink(driver)
        sink.openPassthrough(ac3, Units())
        assertEquals(AudioOutputMode.Passthrough, sink.outputState?.mode)
        assertEquals("ac3", sink.outputState?.codec)
        sink.start()
        while (driver.written.size < 10) Thread.sleep(2)
        sink.setPaused(true)
        val labels = driver.written.map { it[2].toInt() }
        assertEquals(labels.indices.toList(), labels, "whole units, in order")
        assertTrue(driver.written.all { it.size == 3 && it[0] == 0x0B.toByte() })
        sink.close()
        assertEquals("release", driver.calls.last())
    }

    @Test
    fun stopFlushesTheTrackAndCloseReleasesIt() = runBlocking {
        val driver = Driver()
        val sink = sink(driver)
        sink.openPassthrough(ac3, Units())
        sink.start()
        sink.stop()
        assertTrue("flush" in driver.calls, "a stop discards what the receiver holds: ${driver.calls}")
        sink.setDeviceGain(0.5f)
        assertTrue("volume 0.5" in driver.calls)
        sink.close()
        sink.close()
        assertEquals(1, driver.calls.count { it == "release" }, "released once")
        assertEquals(null, sink.outputState)
    }

    @Test
    fun aSecondOpenIsRefused() = runBlocking {
        val sink = sink(Driver())
        sink.openPassthrough(ac3, Units())
        assertFailsWith<IllegalStateException> { sink.openPassthrough(ac3, Units()) }
        sink.close()
    }
}
