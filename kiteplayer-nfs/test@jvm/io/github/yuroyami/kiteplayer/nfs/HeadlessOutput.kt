package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.LatencyQuality
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A sound device with no sound card, as `PacedOutput` of the FFmpeg backend's tests: a thread pulls
 * the engine's samples at the pace of the clock, 10 ms at a time on an exact running total.
 */
internal class HeadlessOutput : OutputBackend {
    override val clock: MonotonicClock = MonotonicClock.System

    override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
        override val name: String = "headless"
        override suspend fun create(): AudioSink = Sink()
    }

    private inner class Sink : AudioSink {
        private var render: AudioRenderCallback? = null
        private var format: AudioFormat? = null

        @Volatile
        private var running = false
        private var puller: Thread? = null
        private var pulled = 0L
        private var since = 0L

        override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat {
            this.render = render
            format = request
            return request
        }

        override suspend fun start() = resume()

        override suspend fun stop() = halt()

        override suspend fun drain() = halt()

        override suspend fun setPaused(paused: Boolean): Boolean {
            if (paused) halt() else resume()
            return true
        }

        override val deviceBufferFrames: Int get() = (format?.sampleRate ?: 48_000) / 100

        override fun latencyNanos(): Long = BUFFER_NANOS

        override val latencyQuality: LatencyQuality = LatencyQuality.Exact

        override val events: Flow<AudioSinkEvent> = emptyFlow()

        override fun close() = halt()

        private fun resume() {
            if (running) return
            val format = checkNotNull(format)
            val callback = checkNotNull(render)
            running = true
            pulled = 0
            since = clock.nanos()
            puller = thread(isDaemon = true, name = "headless-sink") {
                val frames = deviceBufferFrames
                val buffer = Buffer(format, frames)
                while (running) {
                    val due = (clock.nanos() - since) * format.sampleRate / 1_000_000_000L
                    while (running && pulled + frames <= due) {
                        pulled += frames
                        callback.onRender(buffer, frames, since + pulled * 1_000_000_000L / format.sampleRate + BUFFER_NANOS)
                    }
                    Thread.sleep(2)
                }
            }
        }

        private fun halt() {
            running = false
            puller?.join(2_000)
            puller = null
        }
    }

    private class Buffer(override val format: AudioFormat, frames: Int) : AudioSinkBuffer {
        private val samples = FloatArray(frames * format.channels)

        override fun writeInterleaved(source: FloatArray, sourceOffset: Int, destinationFrameOffset: Int, frames: Int) {
            source.copyInto(samples, destinationFrameOffset * format.channels, sourceOffset, sourceOffset + frames * format.channels)
        }

        override fun writeSilence(frameOffset: Int, frames: Int) = Unit
    }

    private companion object {
        const val BUFFER_NANOS = 10_000_000L
    }
}

/** A screen with no window: it counts and closes every frame. */
internal class CountingRenderer : VideoRenderer {
    val frames = AtomicInteger()

    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()

    override fun supports(format: PlayerPixelFormat): Boolean = true

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        frame.close()
        frames.incrementAndGet()
        return true
    }

    override fun vsyncIntervalNanos(): Long? = null

    override fun setViewport(width: Int, height: Int, scale: Float) = Unit

    override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit

    override val events: Flow<RendererEvent> = emptyFlow()

    override val outputSize: VideoSize? get() = null

    override fun close() = Unit
}
