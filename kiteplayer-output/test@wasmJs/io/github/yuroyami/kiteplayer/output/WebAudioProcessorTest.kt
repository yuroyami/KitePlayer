@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs the worklet's own source with a stand-in for the browser, and answers the processor it registers. */
@JsFun(
    """(source) => {
      let made = null;
      class Base { constructor() { this.port = { sent: [], postMessage(m) { this.sent.push(m); }, onmessage: null }; } }
      new Function('AudioWorkletProcessor', 'registerProcessor', source)(Base, (name, type) => { made = new type({ processorOptions: { channels: 1 } }); });
      made.sent = made.port.sent;
      return made;
    }""",
)
private external fun runProcessorSource(source: String): JsAny

@JsFun("(p, frames) => p.port.onmessage({ data: { cmd: 'push', samples: new Float32Array(frames) } })")
private external fun deliverPush(processor: JsAny, frames: Int)

@JsFun("(p, cmd) => p.port.onmessage({ data: { cmd: cmd } })")
private external fun deliver(processor: JsAny, command: String)

@JsFun("(p) => { p.process([], [[new Float32Array(128)]]); }")
private external fun renderQuantum(processor: JsAny)

/** The oldest report, as consumed times 2 to the 26 plus silence, or -1 for none. */
@JsFun("(p) => { const m = p.sent.shift(); return m ? m.consumed * 67108864 + m.silence : -1; }")
private external fun nextReport(processor: JsAny): Double

/** The sink over the worklet's real source, on a render clock of the test's own (#1207). */
class WebAudioProcessorTest {

    /** The worklet, 128 frames at a time at 48 kHz, with every message a millisecond on its way. */
    private class SimulatedWorklet(private val scope: CoroutineScope) : WebAudioDevice {
        private val processor = runProcessorSource(PROCESSOR_SOURCE)
        private var sent = 0
        private var consumed = 0
        private var silence = 0

        init {
            scope.launch {
                while (isActive) {
                    repeat(3) {
                        renderQuantum(processor)
                        reports()
                    }
                    delay(8)
                }
            }
        }

        private fun reports() {
            while (true) {
                val report = nextReport(processor)
                if (report < 0) return
                later {
                    consumed = (report / 67_108_864.0).toInt()
                    silence = (report - consumed * 67_108_864.0).toInt()
                }
            }
        }

        private fun later(block: () -> Unit) {
            scope.launch {
                delay(1)
                block()
            }
        }

        override val sampleRate: Int = 48_000
        override val channels: Int = 1
        /** The feeder finds no room while this is set, as when the page's thread is busy. */
        var busy = false
        override fun queuedFrames(): Int = if (busy) Int.MAX_VALUE / 2 else (sent - consumed).coerceAtLeast(0)
        override fun underrunFrames(): Int = silence
        override fun outputLatencySeconds(): Double? = 0.0
        override fun enqueue(samples: FloatArray, frames: Int) {
            sent += frames
            later { deliverPush(processor, frames) }
        }
        override fun flush() = later { deliver(processor, "flush"); reports() }
        override fun endOfMedia() = later { deliver(processor, "end") }
        override suspend fun resume() = Unit
        override suspend fun suspendPlayback() = Unit
        override fun close() = Unit
    }

    private fun TestScope.sink(device: WebAudioDevice) = WebAudioSink(
        device, backgroundScope,
        object : MonotonicClock {
            override fun nanos(): Long = testScheduler.currentTime * 1_000_000
        },
    )

    private val format = AudioFormat(48_000, 1, SampleFormat.F32)

    private class Source : AudioRenderCallback {
        override fun onRender(destination: AudioSinkBuffer, frames: Int, deadlineNanos: Long): Int = frames
    }

    @Test
    fun aSeekAStartAndAnEndAreNoUnderrun() = runTest {
        val device = SimulatedWorklet(backgroundScope)
        val sink = sink(device)
        val seen = mutableListOf<String>()
        backgroundScope.launch { sink.events.collect { seen += it.toString() } }
        sink.open(format, Source())
        delay(100)
        sink.start()
        delay(500)
        repeat(5) {
            sink.stop()
            delay(60)
            sink.start()
            delay(503)
        }
        sink.drain()
        delay(300)
        sink.start()
        delay(500)
        assertEquals(emptyList(), seen)
        sink.close()
    }

    @Test
    fun aQueueThatRunsDryIsOne() = runTest {
        val device = SimulatedWorklet(backgroundScope)
        val sink = sink(device)
        val seen = mutableListOf<String>()
        backgroundScope.launch { sink.events.collect { seen += it.toString() } }
        sink.open(format, Source())
        sink.start()
        delay(300)
        assertEquals(emptyList(), seen)
        device.busy = true
        delay(200)
        device.busy = false
        delay(200)
        assertTrue(seen.isNotEmpty(), "a gap in the feeding was not reported")
        sink.close()
    }
}
