package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.LatencyQuality
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope

/** The sound device of a [TestPlayer]: it takes the sound at the pace of the test's time and drops it. */
internal class TestDevice(private val scope: TestScope) : OutputBackend {

    override val clock: MonotonicClock = object : MonotonicClock {
        override fun nanos(): Long = scope.testScheduler.currentTime * 1_000_000
    }

    override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
        override val name: String get() = "test"
        override suspend fun create(): AudioSink = Sink()
    }

    private inner class Sink : AudioSink {
        private var render: AudioRenderCallback? = null
        private var format: AudioFormat? = null
        private var pulls: Job? = null

        override val deviceBufferFrames: Int get() = 512
        override val latencyQuality: LatencyQuality get() = LatencyQuality.Exact
        override val events: Flow<AudioSinkEvent> get() = emptyFlow()

        override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat {
            this.render = render
            format = request
            return request
        }

        override suspend fun start() = pull()

        override suspend fun stop() = halt()

        override suspend fun drain() = halt()

        override suspend fun setPaused(paused: Boolean): Boolean {
            if (paused) halt() else pull()
            return true
        }

        override fun latencyNanos(): Long = 0

        override fun close() {
            halt()
            render = null
        }

        private fun halt() {
            pulls?.cancel()
            pulls = null
        }

        private fun pull() {
            val format = format ?: return
            if (pulls != null) return
            val buffer = Dropped(format)
            val periodNanos = deviceBufferFrames * 1_000_000_000L / format.sampleRate
            pulls = scope.backgroundScope.launch {
                // An exact running total, because the time of a test has whole milliseconds only.
                var due = clock.nanos()
                while (true) {
                    val _ = render?.onRender(buffer, deviceBufferFrames, clock.nanos() + periodNanos)
                    due += periodNanos
                    delay(((due - clock.nanos() + 999_999) / 1_000_000).coerceAtLeast(1))
                }
            }
        }
    }

    private class Dropped(override val format: AudioFormat) : AudioSinkBuffer {
        override fun writeInterleaved(source: FloatArray, sourceOffset: Int, destinationFrameOffset: Int, frames: Int) = Unit
        override fun writeSilence(frameOffset: Int, frames: Int) = Unit
    }
}
