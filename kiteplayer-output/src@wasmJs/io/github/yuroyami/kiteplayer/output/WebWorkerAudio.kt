@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.js.JsAny
import kotlin.js.Promise

/**
 * The page's half of the sound of a player that runs in a Web Worker (#100): the `AudioContext`
 * and the `AudioWorklet`, which only a page may own, and the port a worker writes the sound to.
 *
 * An application uses `KitePlayerWorker` in `kiteplayer`, which builds this itself. The worker
 * writes blocks to [workerPort] and the worklet reports back on it, so the page's thread is not in
 * the path of the sound at all.
 */
public class WebWorkletAudio private constructor(private val state: JsAny) {

    /** The worker's end of the channel to the worklet. Transfer it to the worker, once. */
    public val workerPort: JsAny get() = webWorkletPort(state)

    /** The rate of the page's audio device, which the worker's sink resamples to. */
    public val sampleRate: Int get() = webWorkletSampleRate(state).toInt()

    /** The channels the destination carries, which may be fewer than were asked for. */
    public val channels: Int get() = webWorkletChannels(state)

    /** Seconds between handing a frame over and hearing it, or null when the browser gives no figure. */
    public val outputLatencySeconds: Double? get() = webWorkletLatency(state).takeIf { it >= 0.0 }

    /**
     * Starts the device. A browser starts audio only inside a user gesture, so call this from the
     * gesture's own handler, not after an await.
     */
    public fun resume(): Unit = webWorkletResume(state)

    /** Stops the device without closing it, as a pause does. */
    public fun suspend(): Unit = webWorkletSuspend(state)

    /**
     * What the worker's player does, for [WebAudioSession]: whether its sound plays, and whether its
     * volume is above zero. Null leaves a value as it was. It starts stopped and audible.
     */
    @io.github.yuroyami.kiteplayer.KitePlayerInternalApi
    public fun tellSound(playing: Boolean? = null, audible: Boolean? = null): Unit =
        webAudioSessionUse(state, playing, audible)

    /** Disconnects the worklet and closes the context. */
    public fun close() {
        webAudioSessionLeave(state)
        webWorkletClose(state)
    }

    public companion object {
        /**
         * Builds the context and the worklet, or returns null where Web Audio does not exist, as in
         * `nodejs`. [channels] is what is asked of the destination; [WebWorkletAudio.channels] says
         * what it gives.
         */
        public suspend fun createOrNull(channels: Int = 2): WebWorkletAudio? {
            installWebAudioUnlock()
            return awaitJs(webWorkletSetup(PROCESSOR_SOURCE, channels), discardLate = ::webWorkletClose)?.let(::WebWorkletAudio)
        }
    }
}

/**
 * The output backend of a player that runs in a Web Worker (#100): the worker's clock, and a sink
 * that writes to the page's worklet through [port], the [WebWorkletAudio.workerPort] the page
 * transferred. [sampleRate], [channels] and [outputLatencySeconds] are the page's figures.
 *
 * A worker cannot start or stop the page's device, so [control] asks the page to: true to resume
 * and false to suspend. The page decides; a browser starts audio only inside a user gesture.
 *
 * An application uses `KitePlayerWorker` in `kiteplayer`, which builds this inside its worker.
 */
@OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)
public fun workerOutputBackend(
    port: JsAny,
    sampleRate: Int,
    channels: Int,
    outputLatencySeconds: Double?,
    control: (resume: Boolean) -> Unit,
): OutputBackend = workerOutputBackend(port, sampleRate, channels, { outputLatencySeconds }, control)

/**
 * [workerOutputBackend] whose output latency is read from [outputLatencySeconds] on every ask, so
 * the page can send the figure again when it changes, as when the sound moves to Bluetooth
 * headphones (#901). The worker of `KitePlayerWorker` builds its backend through this one.
 */
@io.github.yuroyami.kiteplayer.KitePlayerInternalApi
public fun workerOutputBackend(
    port: JsAny,
    sampleRate: Int,
    channels: Int,
    outputLatencySeconds: () -> Double?,
    control: (resume: Boolean) -> Unit,
): OutputBackend {
    val shared = WorkletPort(port, channels)
    return object : OutputBackend {
        override val clock: MonotonicClock get() = WebMonotonicClock
        override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
            override val name: String = "web-worker-audioworklet"
            override suspend fun create(): AudioSink = WebAudioSink(
                WorkletPortDevice(shared, sampleRate, channels, outputLatencySeconds, control),
                CoroutineScope(Dispatchers.Default),
                WebMonotonicClock,
            )
        }
        // A worker has an OffscreenCanvas, so text cues are drawn there too (#559).
        override val subtitleRasterizer: SubtitleRasterizer? get() = WebSubtitleRasterizer.orNull()
    }
}

/**
 * The worker's end of the channel to the worklet, with the counters of everything sent over it.
 * One per backend, so a second sink on the same port counts on from where the first one stopped,
 * as the worklet's own count does.
 */
internal class WorkletPort(port: JsAny, channels: Int) {
    val state: JsAny = webPortSetup(port, channels, WEB_BLOCK_FRAMES)

    /** The device that last asked the page to play. */
    var player: WorkletPortDevice? = null
}

/** A [WebAudioDevice] over the page's worklet, through [port]. Closing it leaves the port to the backend. */
internal class WorkletPortDevice(
    private val port: WorkletPort,
    override val sampleRate: Int,
    override val channels: Int,
    /** The page's latest output latency, read on every ask (#901). */
    private val latencySeconds: () -> Double?,
    private val control: (Boolean) -> Unit,
) : WebAudioDevice {

    override fun queuedFrames(): Int = webAudioQueued(port.state)

    override fun underrunFrames(): Int = webAudioSilence(port.state)

    override fun outputLatencySeconds(): Double? = latencySeconds()

    /**
     * Sends one block to the worklet in two crossings, packed as [packSamples] packs it, with its
     * buffer transferred rather than copied (#909). It crossed once per sample before, on the
     * worker's only thread, beside demux and decode.
     */
    override fun enqueue(samples: FloatArray, frames: Int) {
        if (frames <= 0) return
        webPortPush(port.state, samplesOf(packSamples(samples, frames * channels)), frames)
    }

    override fun flush(): Unit = webPortFlush(port.state)

    override fun endOfMedia(): Unit = webPortEnd(port.state)

    override suspend fun resume() {
        port.player = this
        control(true)
    }

    /** Only for the sink that plays: the sink of an item that ended does not stop the next one's (#1221). */
    override suspend fun suspendPlayback() {
        if (port.player === this) control(false)
    }

    override val outlivesSink: Boolean get() = true

    override fun close(): Unit = webPortFlush(port.state)
}

/**
 * The context and the worklet, as the page's sink builds them, with a channel whose one end goes to
 * the worklet and whose other end is kept for the worker. Resolves to null with no Web Audio.
 */
@JsFun(
    """(src, wanted) => {
      const Ctor = (typeof AudioContext !== 'undefined') ? AudioContext
                 : (typeof webkitAudioContext !== 'undefined') ? webkitAudioContext : null;
      if (!Ctor || typeof Blob === 'undefined' || typeof URL === 'undefined' || typeof MessageChannel === 'undefined') {
        return Promise.resolve(null);
      }
      let ctx;
      // 'playback' asks for the buffer of the lowest power, not of the lowest delay (#1221).
      try { ctx = new Ctor({ latencyHint: 'playback' }); } catch (e) { return Promise.resolve(null); }
      if (!ctx.audioWorklet) { try { ctx.close(); } catch (e) {} return Promise.resolve(null); }
      const max = ctx.destination.maxChannelCount || 2;
      const channels = Math.max(1, Math.min(wanted, max));
      const url = URL.createObjectURL(new Blob([src], { type: 'application/javascript' }));
      return ctx.audioWorklet.addModule(url).then(() => {
        URL.revokeObjectURL(url);
        const node = new AudioWorkletNode(ctx, 'kite-sink', {
          numberOfInputs: 0,
          numberOfOutputs: 1,
          outputChannelCount: [channels],
          processorOptions: { channels: channels, reportEvery: 4 },
        });
        try { ctx.destination.channelCount = channels; } catch (e) {}
        node.connect(ctx.destination);
        const channel = new MessageChannel();
        node.port.postMessage({ cmd: 'port', port: channel.port1 }, [channel.port1]);
        // The page's own gestures and an interruption that ends resume it, as they do for a player
        // on the page itself (#1214).
        const s = { ctx: ctx, node: node, channels: channels, workerPort: channel.port2, paused: false, closed: false };
        globalThis.__kiteAudioWatch(s);
        return s;
      }).catch(() => { try { URL.revokeObjectURL(url); ctx.close(); } catch (e) {} return null; });
    }""",
)
private external fun webWorkletSetup(source: String, channels: Int): Promise<JsAny?>

@JsFun("(s) => s.workerPort")
private external fun webWorkletPort(state: JsAny): JsAny

@JsFun("(s) => s.ctx.sampleRate")
private external fun webWorkletSampleRate(state: JsAny): Double

@JsFun("(s) => s.channels")
private external fun webWorkletChannels(state: JsAny): Int

@JsFun(
    """(s) => (typeof s.ctx.outputLatency === 'number') ? s.ctx.outputLatency
             : (typeof s.ctx.baseLatency === 'number') ? s.ctx.baseLatency : -1""",
)
private external fun webWorkletLatency(state: JsAny): Double

@JsFun("(s) => { s.paused = false; s.ctx.resume().catch(() => {}); }")
private external fun webWorkletResume(state: JsAny)

@JsFun("(s) => { s.paused = true; s.ctx.suspend().catch(() => {}); }")
private external fun webWorkletSuspend(state: JsAny)

@JsFun(
    """(s) => {
      s.closed = true;
      globalThis.__kiteAudioUnwatch(s);
      try { s.node.disconnect(); } catch (e) {}
      try { s.ctx.close(); } catch (e) {}
    }""",
)
private external fun webWorkletClose(state: JsAny)

/**
 * The worker's state for one port: the three counters the page's sink keeps,
 * with the worklet's reports arriving on the port itself. Same field names as the page's state, so
 * the queue and silence readers of [WebAudioWorkletDevice] read both.
 */
@JsFun(
    """(port, channels, blockFrames) => {
      const s = { port: port, channels: channels, sent: 0, consumed: 0, silence: 0 };
      port.onmessage = (e) => {
        const d = e.data;
        if (d && typeof d.consumed === 'number') { s.consumed = d.consumed; s.silence = d.silence; }
      };
      return s;
    }""",
)
private external fun webPortSetup(port: JsAny, channels: Int, blockFrames: Int): JsAny

/** Hands [samples], a fresh `Float32Array`, to the worklet, transferring its buffer rather than copying it. */
@JsFun(
    """(s, samples, frames) => {
      s.port.postMessage({ cmd: 'push', samples: samples }, [samples.buffer]);
      s.sent += frames;
    }""",
)
private external fun webPortPush(state: JsAny, samples: JsAny, frames: Int)

@JsFun("(s) => { s.port.postMessage({ cmd: 'flush' }); }")
private external fun webPortFlush(state: JsAny)

@JsFun("(s) => { s.port.postMessage({ cmd: 'end' }); }")
private external fun webPortEnd(state: JsAny)
