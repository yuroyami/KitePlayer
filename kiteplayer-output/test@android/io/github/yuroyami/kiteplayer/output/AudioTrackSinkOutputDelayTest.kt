package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The head path's output delay (#821). A scripted device with 200 ms of delay after its play head:
 * the head runs 1024 frames behind what the sink wrote, and a timestamp names the frame heard now,
 * 200 ms behind the head. The device can withhold timestamps, as a device does after a resume.
 */
class AudioTrackSinkOutputDelayTest {

    private class Clock(@Volatile var now: Long) : MonotonicClock {
        override fun nanos(): Long = now
    }

    private class DelayedDevice(private val clock: Clock, @Volatile var route: String?) : AudioTrackDriver {
        override val bufferSizeInFrames: Int = 2048
        override val sessionId: Int = 1
        @Volatile private var written = 0L

        /** False withholds every timestamp, as a device does after a resume. */
        @Volatile var givesTimestamps = true

        private val out = DriverTimestamp()

        override fun onWriterThreadStart() {}
        override fun play() {}
        override fun pause() {}
        override fun stop() {}
        override fun flush() {}
        override fun release() {}
        override fun setVolume(gain: Float) {}

        override fun write(source: FloatArray, offsetFloats: Int, sizeFloats: Int): Int {
            written += sizeFloats / CHANNELS
            // Paces the writer, so the test reads the deadlines of a few hundred blocks, not millions.
            Thread.sleep(1)
            return sizeFloats
        }

        private fun head(): Long = (written - QUEUED_FRAMES).coerceAtLeast(0)

        override fun timestamp(): DriverTimestamp? {
            if (!givesTimestamps) return null
            val heard = head() - DELAY_FRAMES
            if (heard < 0) return null
            out.framePosition = heard
            out.nanoTime = clock.now
            return out
        }

        override fun playbackHeadPosition(): Int = head().toInt()
        override fun routeKey(): String? = route
    }

    /** Keeps each block's deadline beside the time its last frame is truly heard on [device]. */
    private class Recorder(private val clock: Clock) : AudioRenderCallback {
        val errors = mutableListOf<Long>()
        override fun onRender(destination: AudioSinkBuffer, frames: Int, deadlineNanos: Long): Int {
            // What the sink wrote is QUEUED_FRAMES ahead of the head, which is DELAY ahead of the ear.
            val truth = clock.now + AudioTrackSink.framesToNanos(QUEUED_FRAMES + frames + DELAY_FRAMES, RATE)
            synchronized(errors) { errors += deadlineNanos - truth }
            destination.writeSilence(0, frames)
            return frames
        }

        fun size(): Int = synchronized(errors) { errors.size }
        fun last(): Long = synchronized(errors) { errors.last() }
    }

    private val format = AudioFormat(RATE, CHANNELS, SampleFormat.F32)
    private val oneBlock = AudioTrackSink.framesToNanos(512, RATE)

    private fun awaitBlocks(recorder: Recorder, more: Int) {
        val target = recorder.size() + more
        var tries = 0
        while (recorder.size() < target) {
            check(tries++ < 10_000) { "the writer stopped" }
            Thread.sleep(1)
        }
    }

    private fun awaitSource(sink: AudioTrackSink, source: String) {
        var tries = 0
        while (sink.observedDeadlineSource != source) {
            check(tries++ < 10_000) { "the deadline never came from the $source" }
            Thread.sleep(1)
        }
    }

    private fun assertWithinOneBlock(error: Long, what: String) =
        assertTrue(abs(error) <= oneBlock, "$what: the deadline is ${error / 1_000_000} ms off the truth")

    @Test
    fun `after a resume with no timestamp the head path keeps the delay measured before the pause`() = runBlocking {
        val clock = Clock(1_000_000_000L)
        val device = DelayedDevice(clock, route = "speaker")
        val sink = AudioTrackSink({ _, _ -> device }, clock, ConcurrentHashMap())
        val recorder = Recorder(clock)
        sink.open(format, recorder)
        sink.start()
        awaitSource(sink, "timestamp")
        awaitBlocks(recorder, 2)
        assertWithinOneBlock(recorder.last(), "with timestamps")

        sink.setPaused(true)
        device.givesTimestamps = false
        clock.now += 5_000_000_000L
        sink.setPaused(false)
        awaitBlocks(recorder, 3)
        assertEquals("head", sink.observedDeadlineSource)
        assertWithinOneBlock(recorder.last(), "on the head path after the resume")
        sink.stop()
        sink.close()
    }

    @Test
    fun `an accepted timestamp drops the kept delay and so does a change of route`() = runBlocking {
        val clock = Clock(1_000_000_000L)
        val device = DelayedDevice(clock, route = "speaker")
        val sink = AudioTrackSink({ _, _ -> device }, clock, ConcurrentHashMap())
        val recorder = Recorder(clock)
        sink.open(format, recorder)
        sink.start()
        awaitSource(sink, "timestamp")

        // A fresh timestamp after the resume drops what was kept, so a later head block adds nothing.
        sink.setPaused(true)
        device.givesTimestamps = false
        clock.now += 1_000_000_000L
        sink.setPaused(false)
        awaitSource(sink, "head")
        device.givesTimestamps = true
        awaitSource(sink, "timestamp")
        device.givesTimestamps = false
        awaitSource(sink, "head")
        awaitBlocks(recorder, 2)
        assertWithinOneBlock(recorder.last() + DELAY_NANOS, "after an accepted timestamp")

        // A delay measured on the speaker says nothing about a headset.
        device.givesTimestamps = true
        awaitSource(sink, "timestamp")
        sink.setPaused(true)
        device.givesTimestamps = false
        device.route = "headset"
        sink.setPaused(false)
        awaitSource(sink, "head")
        awaitBlocks(recorder, 2)
        assertWithinOneBlock(recorder.last() + DELAY_NANOS, "after a change of route")
        sink.stop()
        sink.close()
    }

    @Test
    fun `a new track on a known route starts from the delay measured there`() = runBlocking {
        val clock = Clock(1_000_000_000L)
        val gaps = ConcurrentHashMap<String, Long>()
        val first = DelayedDevice(clock, route = "headset")
        val measured = AudioTrackSink({ _, _ -> first }, clock, gaps)
        measured.open(format, Recorder(clock))
        measured.start()
        awaitSource(measured, "timestamp")
        measured.stop()
        measured.close()

        for ((route, expected) in listOf("headset" to 0L, "speaker" to -DELAY_NANOS)) {
            val device = DelayedDevice(clock, route).apply { givesTimestamps = false }
            val sink = AudioTrackSink({ _, _ -> device }, clock, gaps)
            val recorder = Recorder(clock)
            sink.open(format, recorder)
            sink.start()
            // Past the first blocks, while the scripted head is still at 0.
            awaitBlocks(recorder, 6)
            assertWithinOneBlock(recorder.last() - expected, "a cold start on the $route")
            sink.stop()
            sink.close()
        }
    }

    private companion object {
        const val RATE = 48_000
        const val CHANNELS = 2
        const val QUEUED_FRAMES = 1_024L
        const val DELAY_FRAMES = 9_600L
        val DELAY_NANOS = AudioTrackSink.framesToNanos(DELAY_FRAMES, RATE)
    }
}
