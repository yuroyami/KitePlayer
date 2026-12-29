@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.FrameShape
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.TrackKind
import kotlin.js.JsAny
import kotlin.js.Promise

/**
 * The browser's own video decoder, offered by the web canvas renderer ahead of FFmpeg's (#642).
 *
 * Which streams it takes is decided per stream with `VideoDecoder.isConfigSupported`:
 *
 * - H.264, HEVC and VP9 only where the browser decodes them in hardware. FFmpeg decodes those three
 *   in the codec module already, so a software route in the browser would buy nothing.
 * - AV1 by any route under [HwdecPolicy.Auto]. The codec module's dav1d decodes on the page's one
 *   thread, while the browser's own AV1 decoder, even in software, runs on threads of its own and
 *   leaves the player's thread free. [HwdecPolicy.Require] asks for hardware, so there AV1 too
 *   goes only to hardware.
 *
 * A stream it declines goes on to the backend's own decoders, which is the fallback.
 *
 * Its frames are browser `VideoFrame`s ([HwSurfaceKind.WebVideoFrame]). Their pixels stay in the
 * browser: the renderer draws each one straight to its canvas and closes it.
 *
 * @param supported answers `isConfigSupported` for a configuration. Tests replace it.
 */
internal class WebCodecsVideoDecoderFactory(
    private val supported: suspend (config: JsAny) -> Boolean = ::browserSupports,
) : VideoDecoderFactory {
    override val name: String = NAME

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? =
        create(stream, hwdec, DeinterlacePolicy.Off)

    override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy, deinterlace: DeinterlacePolicy): VideoDecoder? {
        if (stream.kind != TrackKind.Video || !webCodecsPresent()) return null
        val anyRoute = when (hwdec) {
            HwdecPolicy.Auto -> true
            HwdecPolicy.Require -> false
            HwdecPolicy.Off -> return null
            is HwdecPolicy.Prefer -> if (HwdecKind.WebCodecs in hwdec.order) true else return null
        }
        val config = webCodecsConfigOf(stream) ?: return null
        val size = stream.videoSize
        val description = config.description?.let(::jsBytes)
        val width = size?.width ?: 0
        val height = size?.height ?: 0
        val color = webColorOf(stream)
        val (primaries, transfer, matrix) = webColorNames(color)
        fun configured(acceleration: String) = webCodecsDecoderConfig(
            config.codec, description, width, height, acceleration, primaries, transfer, matrix, color.fullRange,
        )
        val hardware = configured(HARDWARE)
        val route = when {
            supported(hardware) -> HARDWARE
            anyRoute && config.family == WebCodecsFamily.Av1 &&
                supported(configured(NO_PREFERENCE)) -> NO_PREFERENCE
            else -> return null
        }
        val state = webCodecsOpen(configured(route)) ?: return null
        return WebCodecsVideoDecoder(
            state = state,
            codec = config.codec,
            hardware = if (route == HARDWARE) HwdecStatus.HardwareZeroCopy(HwdecKind.WebCodecs) else HwdecStatus.Software,
            stream = stream,
        )
    }

    internal companion object {
        const val NAME: String = "WebCodecs"
        const val HARDWARE: String = "prefer-hardware"
        const val NO_PREFERENCE: String = "no-preference"
    }
}

/**
 * One browser `VideoDecoder`, adapted to the engine's send and receive shape.
 *
 * The browser decodes off the thread and hands each frame to a callback, which queues it in the
 * JavaScript state. [receive] takes from that queue and never waits, so a frame that is not out yet
 * reads as "more input", and the engine's lane retries after its usual short wait. [send] refuses
 * while frames wait to be taken or the browser's own queue is deep, which is the back-pressure the
 * shape asks for. A drain is the browser's `flush`, and [isDrained] turns true once it has settled
 * and every frame is out. A [flush] is the browser's `reset` and a fresh `configure`, after which
 * the decoder waits for a keyframe, as the browser requires.
 *
 * Every frame it holds is closed exactly once: by the renderer it is handed to, or here, by a
 * flush or a close.
 */
internal class WebCodecsVideoDecoder(
    private val state: JsAny,
    private val codec: String,
    override val hardware: HwdecStatus,
    private val stream: PlayerStreamInfo,
) : VideoDecoder {

    private var generation: Generation = Generation.Initial
    private var closed = false
    private var draining = false
    private var drained = false
    private var waitingForKeyframe = true
    private var workedSinceStart = false

    override var damagedInputs: Long = 0L
        private set

    /** The packet bytes, one array used again for each packet, as the issue's decision asks. */
    private var scratch = ByteArray(0)

    override val output: FrameShape = FrameShape.Surface(HwSurfaceKind.WebVideoFrame, PlayerPixelFormat.Opaque)

    override val isDrained: Boolean get() = drained

    override suspend fun send(packet: PlayerPacket?): Boolean {
        check(!closed) { "the WebCodecs decoder is closed" }
        outliveOneFailure()
        if (packet == null) {
            if (!draining) {
                draining = true
                webCodecsDrain(state)
            }
            return true
        }
        if (webCodecsBacklog(state) >= MAX_BACKLOG) return false
        // The browser refuses a delta chunk after a configure, and throws rather than skips it.
        if (waitingForKeyframe && !packet.isKeyframe) return true
        val size = packet.sizeBytes
        if (scratch.size < size) scratch = ByteArray(maxOf(size, scratch.size * 2))
        packet.copyInto(scratch, 0, 0, size)
        val timestamp = (packet.pts ?: packet.dts)?.micros?.toDouble() ?: 0.0
        val duration = packet.duration?.micros?.toDouble() ?: -1.0
        val error = webCodecsDecode(state, latin1Of(scratch, size), packet.isKeyframe, timestamp, duration)
        if (error != null) {
            // Closed: the browser's own error callback says why, and the next call answers it.
            if (failure() == null) throw IllegalStateException("WebCodecs $codec refused a packet: $error")
            return true
        }
        waitingForKeyframe = false
        return true
    }

    override suspend fun receive(): VideoFrame? {
        if (closed) return null
        outliveOneFailure()
        val frame = webCodecsTake(state)
        if (frame != null) {
            workedSinceStart = true
            return WebCodecsVideoFrame(frame, generation, stream)
        }
        if (draining && webCodecsDrainSettled(state)) drained = true
        return null
    }

    override suspend fun flush(newGeneration: Generation) {
        check(!closed) { "the WebCodecs decoder is closed" }
        outliveOneFailure()
        generation = newGeneration
        draining = false
        drained = false
        waitingForKeyframe = true
        val error = webCodecsReset(state)
        if (error != null) throw IllegalStateException("WebCodecs $codec could not start again: $error")
    }

    override fun close() {
        if (closed) return
        closed = true
        webCodecsClose(state)
    }

    private fun failure(): String? = webCodecsError(state)

    /**
     * A browser closes its decoder at the first packet it cannot decode. One damaged packet must not
     * end the picture, so a decoder that gave a picture since it started is made again and goes on
     * at the next keyframe (#1410). One that fails before its first picture has failed for good.
     */
    private fun outliveOneFailure() {
        val reason = failure() ?: return
        // A picture nobody took yet is one it gave too, and it stays.
        val worked = workedSinceStart || webCodecsBacklog(state) > 0
        if (!worked || webCodecsRevive(state) != null) throw IllegalStateException("WebCodecs $codec: $reason")
        workedSinceStart = false
        damagedInputs += 1L
        waitingForKeyframe = true
        if (draining) webCodecsDrain(state)
    }

    override fun toString(): String = "WebCodecs $codec"

    private companion object {
        /** Frames waiting to be taken plus chunks the browser has not started, before a refusal. */
        const val MAX_BACKLOG = 6
    }
}

/**
 * One decoded browser `VideoFrame`. [handle] is the JavaScript object; its pixels never enter
 * Kotlin. [close] closes it in the browser, once.
 */
internal class WebCodecsVideoFrame(
    handle: JsAny,
    override val generation: Generation,
    stream: PlayerStreamInfo,
) : VideoFrame {
    private var current: JsAny? = handle

    /** The browser frame, or null once closed. */
    internal val handle: JsAny? get() = current

    override val pts: Pts = Pts(webFrameTimestamp(handle).toLong())
    override val duration: Pts? = webFrameDuration(handle).takeIf { it >= 0.0 }?.let { Pts(it.toLong()) }
    /**
     * The browser's own two numbers, which are the size WebGL and the canvas read it at, with the
     * pixel shape the file states (#1503). A browser that applied a shape already has a display size
     * of another aspect than its visible rectangle, and then the pixels are square.
     */
    override val size: VideoSize = run {
        val shape = stream.videoSize?.takeIf { it.pixelAspectNumerator > 0 && it.pixelAspectDenominator > 0 && !webFrameIsStretched(handle) }
        VideoSize(
            width = webFrameWidth(handle),
            height = webFrameHeight(handle),
            pixelAspectNumerator = shape?.pixelAspectNumerator ?: 1,
            pixelAspectDenominator = shape?.pixelAspectDenominator ?: 1,
        )
    }
    override val pixelFormat: PlayerPixelFormat get() = PlayerPixelFormat.Opaque
    override val colorSpace: ColorSpaceInfo = stream.colorSpace ?: ColorSpaceInfo()
    override val rotationDegrees: Int = stream.rotationDegrees
    override val mirrored: Boolean = stream.mirrored
    override var crop: io.github.yuroyami.kiteplayer.PictureCrop? = stream.crop?.takeUnless { it.isEmpty || !it.fits(size.width, size.height) }
        private set

    override fun cropTo(crop: io.github.yuroyami.kiteplayer.PictureCrop): Boolean {
        this.crop = crop
        return true
    }
    override val hardwareSurface: HwSurfaceKind get() = HwSurfaceKind.WebVideoFrame

    override fun close() {
        val frame = current ?: return
        current = null
        webFrameClose(frame)
    }
}

/** Whether this global scope has WebCodecs at all: Node and older browsers do not. */
internal fun webCodecsPresent(): Boolean = webHasVideoDecoder()

private suspend fun browserSupports(config: JsAny): Boolean =
    awaitJs(webIsConfigSupported(config))?.let(::webSupportedFlag) ?: false

/** [length] bytes of [bytes] as a JavaScript `Uint8Array`, crossed once as a Latin-1 string. */
private fun latin1Of(bytes: ByteArray, length: Int): JsAny {
    val chars = CharArray(length)
    for (i in 0 until length) chars[i] = (bytes[i].toInt() and 0xFF).toChar()
    return webBytesOfLatin1String(chars.concatToString())
}

internal fun jsBytes(bytes: ByteArray): JsAny = latin1Of(bytes, bytes.size)

/* The JavaScript half. The state object holds the decoder, the frames it has given and not yet
 * handed over, the configuration to start again from, and the first error. */

@JsFun("() => typeof VideoDecoder !== 'undefined' && typeof EncodedVideoChunk !== 'undefined'")
private external fun webHasVideoDecoder(): Boolean

/**
 * The decoder's configuration. The colour is the file's own: a string of VP9 means BT.709 without it,
 * and H.264 and AV1 do not know a colour that only the container states (#1405). A name this browser
 * does not know would refuse the whole configuration, so the colour is then left out.
 *
 * `optimizeForLatency` stays unset. It is for calls: it makes dav1d decode one frame at a time, and
 * this player reads ahead and shows each picture at its own time (#1447).
 */
@JsFun(
    """(codec, description, width, height, acceleration, primaries, transfer, matrix, fullRange) => {
      const config = { codec: codec, hardwareAcceleration: acceleration };
      const color = { fullRange: fullRange };
      if (primaries) color.primaries = primaries;
      if (transfer) color.transfer = transfer;
      if (matrix) color.matrix = matrix;
      try { new VideoColorSpace(color); config.colorSpace = color; } catch (e) {}
      if (description) config.description = description;
      if (width > 0 && height > 0) { config.codedWidth = width; config.codedHeight = height; }
      return config;
    }""",
)
private external fun webCodecsDecoderConfig(
    codec: String,
    description: JsAny?,
    width: Int,
    height: Int,
    acceleration: String,
    primaries: String,
    transfer: String,
    matrix: String,
    fullRange: Boolean,
): JsAny

@JsFun("(config) => VideoDecoder.isConfigSupported(config).then(r => !!(r && r.supported), () => false)")
private external fun webIsConfigSupported(config: JsAny): Promise<JsAny?>

@JsFun("(value) => value === true")
private external fun webSupportedFlag(value: JsAny): Boolean

@JsFun(
    """(config) => {
      const s = { config: config, frames: [], error: null, flushing: null, settled: false, decoder: null };
      s.open = () => {
        const own = new VideoDecoder({
          output: (frame) => { if (s.decoder !== own) frame.close(); else s.frames.push(frame); },
          error: (e) => { if (s.decoder === own && !s.error) s.error = String((e && e.message) || e); },
        });
        s.decoder = own;
        own.configure(config);
      };
      try {
        s.open();
      } catch (e) {
        return null;
      }
      return s;
    }""",
)
private external fun webCodecsOpen(config: JsAny): JsAny?

/** Makes the decoder again after an error closed it. The pictures it gave already stay. Null on success. */
@JsFun(
    """(s) => {
      s.flushing = null;
      s.settled = false;
      s.error = null;
      try {
        s.open();
        return null;
      } catch (e) {
        return String((e && e.message) || e);
      }
    }""",
)
private external fun webCodecsRevive(state: JsAny): String?

@JsFun("(s) => s.frames.length + (s.decoder ? s.decoder.decodeQueueSize : 0)")
private external fun webCodecsBacklog(state: JsAny): Int

@JsFun(
    """(s, data, key, timestamp, duration) => {
      try {
        const init = { type: key ? 'key' : 'delta', timestamp: timestamp, data: data };
        if (duration >= 0) init.duration = duration;
        s.decoder.decode(new EncodedVideoChunk(init));
        return null;
      } catch (e) {
        return String((e && e.message) || e);
      }
    }""",
)
private external fun webCodecsDecode(state: JsAny, data: JsAny, key: Boolean, timestamp: Double, duration: Double): String?

@JsFun("(s) => s.frames.length > 0 ? s.frames.shift() : null")
private external fun webCodecsTake(state: JsAny): JsAny?

@JsFun(
    """(s) => {
      s.settled = false;
      const flushing = s.decoder.flush();
      s.flushing = flushing;
      flushing.then(() => { if (s.flushing === flushing) s.settled = true; },
                    (e) => { if (s.flushing === flushing) { s.settled = true; if (!s.error && s.decoder && s.decoder.state === 'closed') s.error = String((e && e.message) || e); } });
    }""",
)
private external fun webCodecsDrain(state: JsAny)

@JsFun("(s) => s.settled && s.frames.length === 0")
private external fun webCodecsDrainSettled(state: JsAny): Boolean

@JsFun(
    """(s) => {
      for (const f of s.frames) f.close();
      s.frames = [];
      s.flushing = null;
      s.settled = false;
      try {
        s.decoder.reset();
        s.decoder.configure(s.config);
        return null;
      } catch (e) {
        return String((e && e.message) || e);
      }
    }""",
)
private external fun webCodecsReset(state: JsAny): String?

@JsFun(
    """(s) => {
      for (const f of s.frames) f.close();
      s.frames = [];
      const d = s.decoder;
      s.decoder = null;
      s.flushing = null;
      if (d && d.state !== 'closed') { try { d.close(); } catch (e) {} }
    }""",
)
private external fun webCodecsClose(state: JsAny)

@JsFun("(s) => s.error")
private external fun webCodecsError(state: JsAny): String?

@JsFun("(f) => f.timestamp")
private external fun webFrameTimestamp(frame: JsAny): Double

@JsFun("(f) => (f.duration === null || f.duration === undefined) ? -1 : f.duration")
private external fun webFrameDuration(frame: JsAny): Double

@JsFun("(f) => f.displayWidth")
private external fun webFrameWidth(frame: JsAny): Int

@JsFun("(f) => f.displayHeight")
private external fun webFrameHeight(frame: JsAny): Int

/** Whether the browser gave the frame another shape than its stored pixels have, past a rounding. */
@JsFun(
    """(f) => {
      const v = f.visibleRect;
      if (!v || !(v.width > 0) || !(v.height > 0)) return false;
      return Math.abs(f.displayWidth * v.height - f.displayHeight * v.width) > Math.max(v.width, v.height);
    }""",
)
private external fun webFrameIsStretched(frame: JsAny): Boolean

@JsFun("(f) => f.close()")
private external fun webFrameClose(frame: JsAny)

@JsFun("(s) => { const a = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) a[i] = s.charCodeAt(i); return a; }")
private external fun webBytesOfLatin1String(packed: String): JsAny

/**
 * The browser's own video decoder as a renderer offers it (#642), or null where this global scope
 * has no WebCodecs. A web renderer that can draw [io.github.yuroyami.kiteplayer.spi.HwSurfaceKind.WebVideoFrame]
 * frames returns it from `videoDecoderFactories`, as [WebCanvasVideoRenderer] does.
 */
@io.github.yuroyami.kiteplayer.KitePlayerInternalApi
public fun webCodecsDecoderFactory(): VideoDecoderFactory? =
    if (webCodecsPresent()) WebCodecsVideoDecoderFactory() else null

/**
 * The browser `VideoFrame` this frame holds, when it came from [webCodecsDecoderFactory]'s decoder
 * and is still open, and null for any other frame. A renderer draws it, or hands it to
 * `texImage2D`, and closes this frame when it is done with it; the browser frame closes with it.
 */
@io.github.yuroyami.kiteplayer.KitePlayerInternalApi
public fun VideoFrame.browserVideoFrame(): JsAny? = (this as? WebCodecsVideoFrame)?.handle
