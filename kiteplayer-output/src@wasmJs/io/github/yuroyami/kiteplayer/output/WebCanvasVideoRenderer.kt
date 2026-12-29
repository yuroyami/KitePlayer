@file:OptIn(
    io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class,
    io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.FlashGuard
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFlashGuard
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import io.github.yuroyami.kiteplayer.spi.VideoRendererFactory
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.WebCoverage
import io.github.yuroyami.kiteplayer.subtitle.WebRgbaPixels
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.js.JsAny
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Fills a JS byte array with one frame's RGBA, tightly packed, no row padding.
 *
 * This seam exists because of a hard boundary and a hard measurement, and it is the only shape that
 * satisfies both.
 *
 * The boundary: `:kiteplayer-output` must not depend on KiteFFmpeg or FFmpeg, which the module's own
 * build file states and the boundary scans enforce. So the renderer cannot read a frame's pixels
 * itself, exactly as `AndroidSurfaceVideoRenderer` cannot and takes a converter function instead.
 *
 * The measurement: the Android seam hands back a Kotlin `ByteArray`, and on the web that is the
 * slow path by a factor of twenty. Kotlin/Wasm has no bulk typed-array bridge, so pixels in a
 * `ByteArray` cross one byte per JS call, which the web spike measured at 160 to 240 ms per 1080p frame
 * against a 33.3 ms budget. Converting in C and writing straight into the array a canvas is about
 * to draw measured 8.5 to 9.7 ms.
 *
 * So this asks for a FILL rather than a return. The implementation lives wherever KiteFFmpeg is
 * already a dependency, and the pixels never enter Kotlin memory at all.
 */
public fun interface WebFramePainter {
    /**
     * @param destination a JS `Uint8ClampedArray` of exactly width times height times four bytes.
     * @return false when this frame cannot be painted. The renderer counts a drop and carries on.
     */
    public fun paintRgba(frame: VideoFrame, destination: JsAny): Boolean

    /**
     * Whether [paintRgba] tone mapped [frame] from HDR to standard range, asked after it painted
     * the frame (#841).
     *
     * The renderer publishes `RendererEvent.ToneMapEngaged` on the strength of this and nothing
     * else, which the engine turns into `PlaybackWarning.HdrToneMapped` and the snapshot's dynamic
     * range. The default is false, the truthful answer for a painter that does not convert colour:
     * a painter that does must say so, because only it can tell tone mapping apart from handing HDR
     * through untouched. As `AwtFramePainter.toneMapped` on the desktop.
     */
    public fun toneMapped(frame: VideoFrame): Boolean = false
}

/**
 * Draws frames onto an HTML canvas.
 *
 * ### The two canvases, and why there are two
 *
 * The frame is written into an offscreen canvas at its own stored size with `putImageData`, and
 * that canvas is then drawn onto the visible one with `drawImage`. `putImageData` alone would be
 * one step shorter and cannot do the job: it writes raw pixels and ignores every transform, so
 * letterboxing, zoom, pan and rotation would all be impossible and the picture would only ever
 * appear at its stored size in the top-left corner. `drawImage` respects the context transform,
 * which is what makes the geometry law below apply at all.
 *
 * ### What it does not do
 *
 * This is the first web renderer tier: a canvas under the Compose controls, not the single Compose surface where
 * clip, alpha and rotation apply to the video pixels themselves. That is tier two and is not this.
 * The picture controls in [io.github.yuroyami.kiteplayer.VideoAdjustments] are not applied.
 *
 * ### The browser's own decoder
 *
 * Where the browser has WebCodecs, this renderer offers its decoder ahead of FFmpeg's (#642), and
 * draws the browser `VideoFrame`s it gives with one `drawImage` onto the stage, then closes them.
 * Their pixels stay in the browser from decode to screen.
 *
 * ### The flash guard
 *
 * With [FlashGuard.On] each staged picture is measured before it is drawn, and a flashing run is
 * dimmed by laying black over the picture, under the cues (#500, `docs/video-flash-guard.md`). The
 * measurement is one JavaScript loop over 2,304 pixels of the stage, so no pixel enters Kotlin
 * memory. A page has no system setting to follow, so [FlashGuard.FollowSystem] is off here.
 *
 * Not thread-safe, and on the web that is not a constraint: there are no threads. `present` is
 * already `suspend` and runs on the event loop with no worker, no dispatcher and no `runBlocking`.
 *
 * @param keepDisplayAwake whether the page's screen stays awake while pictures are drawn, and for
 *        two seconds after the last one (#238), through [WebDisplayAwake]. In a worker it does
 *        nothing, because a worker has no screen; the page's `KitePlayerWorker` holds it there.
 */
public class WebCanvasVideoRenderer(
    canvas: JsAny,
    private val painter: WebFramePainter,
    private val keepDisplayAwake: Boolean = true,
) : VideoRenderer {

    /** Keeps the original painter constructor, including trailing-lambda calls. */
    public constructor(canvas: JsAny, painter: WebFramePainter) : this(canvas, painter, true)

    private val state: JsAny? = webRendererState(canvas)

    private var viewportWidth: Int = webCanvasWidth(canvas)
    private var viewportHeight: Int = webCanvasHeight(canvas)
    private var scaleMode: VideoScale = VideoScale.Fit
    private var transform: VideoTransform = VideoTransform.Identity
    private var overlay: SubtitleOverlay? = null
    private var overlayHash: Long? = null
    private var closed: Boolean = false

    /** Size and turn of the picture the stage holds, or null while it holds none. */
    private var retainedSize: VideoSize? = null
    private var retainedRotation: Int = 0
    private var retainedMirrored: Boolean = false
    private var retainedCrop: PictureCrop? = null

    /** The flash guard's factor for the retained picture, so a redraw draws it as it was drawn. */
    private var retainedFlashFactor: Float = 1f

    private var flashGuard: FlashGuard = FlashGuard.FollowSystem
    private val guard = VideoFlashGuard()

    /** What the guard read from the last picture it measured, for the tests. */
    internal val flashCells: FloatArray = FloatArray(VideoFlashGuard.MEASURES)

    private val started = TimeSource.Monotonic.markNow()

    /** The flash guard's clock, in nanoseconds: when each picture is drawn. */
    internal var flashNanos: () -> Long = { started.elapsedNow().inWholeNanoseconds }

    /**
     * True from [clearPicture] until the next picture is drawn. The canvas then shows its background
     * and the cues, and draws a change of cue at once, because no frame is coming to carry it.
     */
    private var pictureCleared: Boolean = false

    /** Diagnostics, in the same three counts the Android renderer keeps. */
    public var presentedFrames: Long = 0
        private set
    public var failedFrames: Long = 0
        private set

    private val _events = MutableSharedFlow<RendererEvent>(extraBufferCapacity = 8)
    override val events: Flow<RendererEvent> = _events

    /** Reports a tone mapped stream after an open, at most once a second while it lasts (#841). */
    private val hdrAnnouncer = HdrAnnouncer { _events.tryEmit(it) }

    /**
     * The canvas's backing store, in device pixels: the size [setViewport] set, or the canvas's own
     * size before that. The engine lays subtitles out for it, so text lands in the bars and at the
     * canvas's own pixel size (docs/subtitle-placement.md, rule 2).
     */
    override val outputSize: VideoSize?
        get() = if (state != null && viewportWidth > 0 && viewportHeight > 0) VideoSize(viewportWidth, viewportHeight) else null

    /**
     * A browser `VideoFrame` from the WebCodecs decoder this renderer offers (#642), where the
     * browser has WebCodecs. Such a frame is drawn straight onto the stage and closed, so its pixels
     * never enter Kotlin memory.
     */
    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> =
        if (state != null && webCodecsPresent()) setOf(HwSurfaceKind.WebVideoFrame) else emptySet()

    /**
     * The browser's own decoder, tried before the backend's (#642). It takes AV1 by any route, and
     * H.264, HEVC and VP9 where the browser decodes them in hardware; every other stream goes on to
     * FFmpeg. See [WebCodecsVideoDecoderFactory].
     */
    override fun videoDecoderFactories(): List<io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory> =
        if (state != null && webCodecsPresent()) listOf(decoderFactory) else emptyList()

    /** The factory [videoDecoderFactories] offers. Tests replace it. */
    internal var decoderFactory: io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory = WebCodecsVideoDecoderFactory()

    /**
     * Any software format, because the painter converts rather than this class. [PlayerPixelFormat.Opaque]
     * is refused: as a memory format it means a frame no painter can read, and answering true would
     * let a mis-wired decoder fail per frame instead of at attach. A browser `VideoFrame` is a
     * surface, which [supportedHardwareSurfaces] answers for.
     */
    override fun supports(format: PlayerPixelFormat): Boolean =
        state != null && format != PlayerPixelFormat.Opaque

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        // Ownership rule 2: this renderer owns the frame from here, including on every failure
        // path, and closes it exactly once. `use` is what makes that true without a finally per
        // return, and there are seven returns below.
        frame.use {
            val s = state ?: return false
            if (closed) return false
            val browserFrame = if (frame.hardwareSurface == HwSurfaceKind.WebVideoFrame) {
                (frame as? WebCodecsVideoFrame)?.handle
            } else {
                null
            }
            if (frame.hardwareSurface != null && browserFrame == null) {
                failedFrames++
                return false
            }
            val size = frame.size
            if (size.width <= 0 || size.height <= 0) {
                failedFrames++
                return false
            }
            if (!webRendererStage(s, size.width, size.height)) {
                failedFrames++
                return false
            }
            // Another frame size can give the stage a new, empty canvas, so the retained picture is
            // forgotten until this frame is committed.
            if (size != retainedSize) retainedSize = null
            val staged = if (browserFrame != null) {
                // Drawn by the browser from its own memory, and closed by the `use` above.
                webStageVideoFrame(s, browserFrame, size.width, size.height)
            } else {
                painter.paintRgba(frame, webStageBytes(s))
            }
            if (!staged) {
                failedFrames++
                return false
            }
            // The browser maps its own HDR frames when it draws them onto the stage (#1443).
            if (if (browserFrame != null) frame.sourceIsHdr else painter.toneMapped(frame)) hdrAnnouncer.announce(frame.colorSpace.transfer.name)
            val layout = frameLayout(
                canvasWidth = viewportWidth,
                canvasHeight = viewportHeight,
                size = size,
                rotationDegrees = frame.rotationDegrees,
                mode = scaleMode,
                transform = transform,
                mirrored = frame.mirrored,
                crop = frame.crop,
            )
            val flashFactor = flashFactorFor(s, size, staged = browserFrame != null)
            if (browserFrame == null) webCommitStage(s)
            retainedSize = size
            retainedFlashFactor = flashFactor
            retainedRotation = frame.rotationDegrees
            retainedMirrored = frame.mirrored
            retainedCrop = frame.crop
            pictureCleared = false
            if (layout == null) {
                // A canvas of no size. The picture is kept, and drawn once the canvas gets one: it may
                // be the only one of a player opened paused (#1501).
                failedFrames++
                return false
            }
            drawStage(s, layout, flashFactor)
            drawOverlay(s)
            lastPresent = timeSource.markNow()
            presentedFrames++
            // The page's compositor takes the canvas from here, and tells nobody when it shows it.
            _events.tryEmit(RendererEvent.FramePresented(frame.pts, atNanos = WebMonotonicClock.nanos(), exact = false))
            if (keepDisplayAwake) WebDisplayAwake.framePresented()
            return true
        }
    }

    /**
     * The flash guard's factor for the picture on the stage, 1 when the guard is off. The cells
     * cross from JavaScript as one string of their bytes, as the overlay's pixels cross the other way.
     */
    private fun flashFactorFor(s: JsAny, size: VideoSize, staged: Boolean = false): Float {
        if (flashGuard != FlashGuard.On) return 1f
        // A browser frame is on the stage alone, so a small copy of it is read back for the measure
        // rather than the whole picture (#1449). It stays in JavaScript.
        val packed = if (staged) {
            webSampleStage(s, SAMPLE_WIDTH, SAMPLE_HEIGHT)
            webMeasureStage(s, true, SAMPLE_WIDTH, SAMPLE_HEIGHT, VideoFlashGuard.COLUMNS, VideoFlashGuard.ROWS)
        } else {
            webMeasureStage(s, false, size.width, size.height, VideoFlashGuard.COLUMNS, VideoFlashGuard.ROWS)
        }
        if (packed.length != VideoFlashGuard.MEASURES * 4) return guard.current
        for (i in 0 until VideoFlashGuard.MEASURES) {
            val at = i * 4
            val bits = packed[at].code or (packed[at + 1].code shl 8) or (packed[at + 2].code shl 16) or (packed[at + 3].code shl 24)
            flashCells[i] = Float.fromBits(bits)
        }
        return guard.factorFor(flashCells, flashNanos())
    }

    /**
     * The flash guard's mode (#500). A change of mode starts the history afresh, as taking the
     * picture off does.
     */
    override fun setFlashGuard(mode: FlashGuard) {
        if (flashGuard == mode) return
        flashGuard = mode
        guard.reset()
        // A paused picture held dimmed is brightened at once when the guard stops dimming, rather
        // than at the next frame, which a paused player never draws (#737).
        if (mode != FlashGuard.On && retainedFlashFactor < 1f) {
            retainedFlashFactor = 1f
            state?.let(::redrawRetained)
        }
    }

    private fun drawStage(s: JsAny, layout: FrameLayout, flashFactor: Float) {
        webDrawStage(
            state = s,
            sourceLeft = layout.sourceLeft,
            sourceTop = layout.sourceTop,
            sourceWidth = layout.sourceWidth,
            sourceHeight = layout.sourceHeight,
            drawLeft = layout.drawLeft,
            drawTop = layout.drawTop,
            drawWidth = layout.drawWidth,
            drawHeight = layout.drawHeight,
            centerX = layout.centerX,
            centerY = layout.centerY,
            rotation = layout.rotationDegrees,
            mirrored = layout.mirrored,
            dim = flashFactor,
        )
    }

    /**
     * Draws the retained picture and its subtitles again, at the current viewport.
     *
     * Resizing a canvas clears it, and a paused player sends no frame that would paint it again. The
     * stage still holds the last picture, so it is drawn from there, exactly as [present] drew it.
     */
    private fun redrawRetained(s: JsAny) {
        if (closed) return
        if (pictureCleared) return drawBackground(s)
        val size = retainedSize ?: return
        val layout = frameLayout(
            canvasWidth = viewportWidth,
            canvasHeight = viewportHeight,
            size = size,
            rotationDegrees = retainedRotation,
            mode = scaleMode,
            transform = transform,
            mirrored = retainedMirrored,
            crop = retainedCrop,
        ) ?: return
        drawStage(s, layout, retainedFlashFactor)
        drawOverlay(s)
    }

    /** The canvas's background with the cues over it, for a picture taken off. */
    private fun drawBackground(s: JsAny) {
        webClearCanvas(s)
        drawOverlay(s)
    }

    /**
     * Subtitles, drawn above the picture and the bars, NOT with the picture's transform.
     *
     * The overlay's viewport maps onto the whole canvas, each axis on its own (rule 1 of
     * docs/subtitle-placement.md). The engine lays it out for [outputSize], so the scale is 1 except
     * between a resize and the engine's next layout.
     *
     * Uploaded only when [SubtitleOverlay.contentHash] changes. A typeset picture arrives as a
     * JavaScript array and is read there, with no copy through Kotlin (#898). Other pixels are a
     * Kotlin `ByteArray`, and Kotlin/Wasm has no typed-array bridge, so they cross once as a
     * Latin-1 string. One call per image either way, never one per byte.
     *
     * The overlay is premultiplied and an `ImageData` holds straight alpha, which `putImageData`
     * multiplies in again, so a JavaScript loop divides the colours by their alpha (#607). An image of
     * coverage gets its colour there too (#1378).
     */
    private fun drawOverlay(s: JsAny) {
        val current = overlay
        if (current == null) {
            if (overlayHash != null) {
                overlayHash = null
                overlayParts.clear()
                webClearOverlay(s)
            }
            return
        }
        if (overlayHash != current.contentHash) {
            webBeginOverlay(s, current.images.size)
            val canvases = overlayParts.update(current.images)
            current.images.forEachIndexed { index, image -> webOverlayCommit(s, canvases[index], image.x, image.y) }
            overlayHash = current.contentHash
        }
        val scaleX = if (current.viewportWidth > 0) viewportWidth.toFloat() / current.viewportWidth else 1f
        val scaleY = if (current.viewportHeight > 0) viewportHeight.toFloat() / current.viewportHeight else 1f
        webPaintOverlay(s, scaleX, scaleY)
    }

    /** One canvas for each overlay bitmap, kept while the overlay shows the same bitmap (#1378). */
    private val overlayParts = OverlayParts<JsAny> { bitmap ->
        webOverlayImage(bitmap.width, bitmap.height)?.also { handle ->
            val coverage = bitmap.source as? WebCoverage
            if (coverage != null) webCoverageInto(coverage.array, coverage.palette(), webImageData(handle))
            else webStraightAlphaInto(overlayPixels(bitmap), webImageData(handle))
            webPutImage(handle)
        }
    }

    /**
     * Null, honestly. `requestAnimationFrame` follows the display and a page can read
     * `screen.refreshRate` nowhere portable, so a guess here would be a number the schedule trusts.
     * Rule 4 says the cost of null is smoothness on a high refresh display and nothing else.
     */
    override fun vsyncIntervalNanos(): Long? = null

    /**
     * The canvas's BACKING STORE is sized here, which is the only place that can be right.
     *
     * A canvas has two sizes: the CSS box the page lays out, and the pixel buffer it draws into.
     * Leaving the buffer at its 300x150 default and stretching it by CSS is the standard way to get
     * a blurry canvas, and no amount of correct geometry above fixes it. [scale] is the device
     * pixel ratio, so a HiDPI display gets the pixels it actually has.
     *
     * Resizing clears the canvas, so the retained picture is drawn again at the new size. That is
     * what keeps a paused picture on screen when a page moves its canvas into a picture in picture
     * window and back.
     */
    override fun setViewport(width: Int, height: Int, scale: Float) {
        val s = state ?: return
        val pixelWidth = (width * scale).toInt().coerceAtLeast(0)
        val pixelHeight = (height * scale).toInt().coerceAtLeast(0)
        viewportWidth = pixelWidth
        viewportHeight = pixelHeight
        webResizeCanvas(s, pixelWidth, pixelHeight)
        redrawRetained(s)
    }

    /** The canvas has no shader, so the engine warns when a render quality is set (#769). */
    override val appliesRenderQuality: Boolean get() = false

    /** The canvas draws the decoded picture as it is, so the engine warns when picture controls are set (#610). */
    override val appliesAdjustments: Boolean get() = false

    /**
     * The renderer answers `redrawsHeldPicture` true, so the engine sends no frame after a change of
     * look under a pause: each of these draws the held picture again itself (#734).
     */
    override fun setScaleMode(mode: VideoScale) {
        if (scaleMode == mode) return
        scaleMode = mode
        state?.let(::redrawRetained)
    }

    override fun setTransform(transform: VideoTransform) {
        if (this.transform == transform) return
        this.transform = transform
        state?.let(::redrawRetained)
    }

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        this.overlay = overlay
        // While a picture plays the next present draws the cue above that frame, and a cue can
        // change at every frame, so it is not drawn twice. With no frame for a while, as under a
        // pause, or with the picture taken off, none is coming, so the cue is drawn now (#734).
        val s = state ?: return
        if (closed) return
        if (pictureCleared || lastPresent.elapsedNow() >= OVERLAY_ALONE_AFTER) redrawRetained(s)
    }

    /** The clock [lastPresent] reads, which a test replaces. */
    internal var timeSource: TimeSource = TimeSource.Monotonic

    /** When [present] last drew a frame. */
    private var lastPresent = timeSource.markNow()

    /**
     * Takes the picture off (#530): the canvas shows its background, transparent as between the
     * bars, with the cues over it, until the next picture. The stage keeps its storage for that
     * picture, but nothing draws from it again.
     */
    override fun clearPicture() {
        val s = state ?: return
        if (closed) return
        pictureCleared = true
        retainedSize = null
        guard.reset()
        drawBackground(s)
    }

    /** Scaled down from the stage, which holds the stored picture alone (#1668). */
    override suspend fun sampleShown(columns: Int, rows: Int): io.github.yuroyami.kiteplayer.spi.ShownSample? {
        val s = state ?: return null
        if (closed || retainedSize == null) return null
        val packed = webReadStage(s, columns, rows)
        if (packed.length != columns * rows * 4) return null
        return io.github.yuroyami.kiteplayer.spi.ShownSample(ByteArray(packed.length) { packed[it].code.toByte() })
    }

    override fun close() {
        if (closed) return
        closed = true
        overlay = null
        overlayHash = null
        retainedSize = null
        state?.let(::webReleaseState)
    }
}

/** Builds [WebCanvasVideoRenderer]s for one canvas. See [WebCanvasVideoRenderer] for [keepDisplayAwake]. */
public class WebCanvasVideoRendererFactory(
    private val canvas: JsAny,
    private val painter: WebFramePainter,
    private val keepDisplayAwake: Boolean = true,
) : VideoRendererFactory {
    /** Keeps the original painter constructor, including trailing-lambda calls. */
    public constructor(canvas: JsAny, painter: WebFramePainter) : this(canvas, painter, true)

    override val name: String = "web-canvas"
    override suspend fun create(): VideoRenderer = WebCanvasVideoRenderer(canvas, painter, keepDisplayAwake)
}

/** The small copy the flash guard measures, as `KiteVideo` on the web does: four points or more in each cell. */
private const val SAMPLE_WIDTH = 192
private const val SAMPLE_HEIGHT = 108

/* The JS half. Every call takes the state object, so nothing here holds a JS reference in Kotlin
 * beyond that one handle, and the whole draw is a handful of crossings per frame. */

/**
 * Null when the element is not a canvas or has no 2d context, which
 * [WebCanvasVideoRenderer.supports] then reports.
 */
@JsFun(
    """(canvas) => {
      if (!canvas || typeof canvas.getContext !== 'function') return null;
      const ctx = canvas.getContext('2d');
      if (!ctx) return null;
      return { canvas: canvas, ctx: ctx, stage: null, sctx: null, image: null, w: 0, h: 0, overlay: [], pending: null };
    }""",
)
private external fun webRendererState(canvas: JsAny): JsAny?

@JsFun("(c) => (c && typeof c.width === 'number') ? c.width : 0")
private external fun webCanvasWidth(canvas: JsAny): Int

@JsFun("(c) => (c && typeof c.height === 'number') ? c.height : 0")
private external fun webCanvasHeight(canvas: JsAny): Int

/**
 * The offscreen canvas the frame is written into, rebuilt only when the frame size changes.
 *
 * `OffscreenCanvas` where it exists and a detached element otherwise, so this works in a worker as
 * well as a page, which the worker work will need.
 */
@JsFun(
    """(s, w, h) => {
      if (s.w === w && s.h === h && s.stage) return true;
      let stage = null;
      if (typeof OffscreenCanvas !== 'undefined') { stage = new OffscreenCanvas(w, h); }
      else if (typeof document !== 'undefined') { stage = document.createElement('canvas'); stage.width = w; stage.height = h; }
      if (!stage) return false;
      const sctx = stage.getContext('2d');
      if (!sctx) return false;
      s.stage = stage; s.sctx = sctx; s.image = null; s.w = w; s.h = h;
      return true;
    }""",
)
private external fun webRendererStage(state: JsAny, width: Int, height: Int): Boolean

/** The bytes a painter fills, made at the first picture that needs them: a browser frame does not (#1449). */
@JsFun("(s) => { if (!s.image) s.image = s.sctx.createImageData(s.w, s.h); return s.image.data; }")
private external fun webStageBytes(state: JsAny): JsAny

/** Draws a browser `VideoFrame` onto the stage at its own size. False when the browser refuses it. */
@JsFun(
    """(s, frame, w, h) => {
      try { s.sctx.drawImage(frame, 0, 0, w, h); return true; } catch (e) { return false; }
    }""",
)
private external fun webStageVideoFrame(state: JsAny, frame: JsAny, width: Int, height: Int): Boolean

/** The stage scaled to [columns] by [rows], its RGBA as one string of bytes, or an empty one when it cannot be read. */
@JsFun(
    """(s, w, h) => {
      try {
        if (!s.colours || s.colours.canvas.width !== w || s.colours.canvas.height !== h) {
          const c = (typeof OffscreenCanvas !== 'undefined') ? new OffscreenCanvas(w, h)
                  : Object.assign(document.createElement('canvas'), { width: w, height: h });
          s.colours = c.getContext('2d', { willReadFrequently: true });
        }
        s.colours.drawImage(s.stage, 0, 0, w, h);
        const d = s.colours.getImageData(0, 0, w, h).data;
        let out = "";
        for (let i = 0; i < d.length; i += 8192) out += String.fromCharCode.apply(null, d.subarray(i, i + 8192));
        return out;
      } catch (e) { return ""; }
    }""",
)
private external fun webReadStage(state: JsAny, columns: Int, rows: Int): String

/** Draws the stage into a small canvas and keeps that one's pixels for [webMeasureStage]. */
@JsFun(
    """(s, w, h) => {
      if (!s.small) {
        const c = (typeof OffscreenCanvas !== 'undefined') ? new OffscreenCanvas(w, h)
                : Object.assign(document.createElement('canvas'), { width: w, height: h });
        s.small = c.getContext('2d', { willReadFrequently: true });
      }
      s.small.drawImage(s.stage, 0, 0, w, h);
      s.sample = s.small.getImageData(0, 0, w, h).data;
    }""",
)
private external fun webSampleStage(state: JsAny, width: Int, height: Int)

/**
 * Measures the staged picture for the flash guard exactly as `VideoFlashGuard.cellsFromRgba` does,
 * from four by four points in each cell, in linear light: each cell's mean relative luminance with
 * the BT.709 weights, then each cell's mean red measure, then the share of each cell that is a
 * saturated red. Answers the 32-bit floats as one string of their bytes, low byte first.
 */
@JsFun(
    """(s, sampled, w, h, columns, rows) => {
      if (!s.linear) {
        s.linear = new Float32Array(256);
        for (let c = 0; c < 256; c++) { const e = c / 255; s.linear[c] = e <= 0.04045 ? e / 12.92 : Math.pow((e + 0.055) / 1.055, 2.4); }
      }
      const count = columns * rows;
      if (!s.cells || s.cells.length !== count * 3) { s.cells = new Float32Array(count * 3); s.cellBytes = new Uint8Array(s.cells.buffer); }
      const t = s.linear, d = sampled ? s.sample : s.image.data, cells = s.cells, n = 4;
      for (let row = 0; row < rows; row++) {
        const top = Math.trunc(row * h / rows), bottom = Math.trunc((row + 1) * h / rows);
        for (let column = 0; column < columns; column++) {
          const left = Math.trunc(column * w / columns), right = Math.trunc((column + 1) * w / columns);
          let sum = 0, redSum = 0, saturated = 0;
          for (let sy = 0; sy < n; sy++) {
            const y = Math.min(h - 1, Math.max(0, top + Math.trunc((2 * sy + 1) * (bottom - top) / (2 * n))));
            for (let sx = 0; sx < n; sx++) {
              const x = Math.min(w - 1, Math.max(0, left + Math.trunc((2 * sx + 1) * (right - left) / (2 * n))));
              const at = (y * w + x) * 4;
              const r = t[d[at]], g = t[d[at + 1]], b = t[d[at + 2]];
              sum += 0.2126 * r + 0.7152 * g + 0.0722 * b;
              const measure = r - g - b;
              if (measure > 0) redSum += measure;
              if (r > 0 && r >= Math.fround(Math.fround(0.8) * Math.fround(r + g + b))) saturated++;
            }
          }
          const cell = row * columns + column;
          cells[cell] = sum / (n * n);
          cells[count + cell] = redSum / (n * n);
          cells[2 * count + cell] = saturated / (n * n);
        }
      }
      let out = "";
      for (let i = 0; i < s.cellBytes.length; i += 8192) out += String.fromCharCode.apply(null, s.cellBytes.subarray(i, i + 8192));
      return out;
    }""",
)
private external fun webMeasureStage(state: JsAny, sampled: Boolean, width: Int, height: Int, columns: Int, rows: Int): String

@JsFun("(s) => { s.sctx.putImageData(s.image, 0, 0); }")
private external fun webCommitStage(state: JsAny)

/**
 * Clears the visible canvas and draws the staged picture through the geometry law.
 *
 * The turn is applied about the layout's centre and the picture drawn into the pre-turn rectangle,
 * which is exactly what the Android renderer does with the same [FrameLayout], so the two cannot
 * disagree about where a rotated frame lands. A mirror is set after the turn, so it applies to the
 * picture first. Only the layout's source rectangle of the stage is drawn, which is how a crop
 * comes off before both.
 *
 * A `dim` below 1 is the flash guard's factor: black over the picture at `1 - dim` leaves `dim` of
 * each encoded value under it, and the bars stay as they were.
 *
 * The high smoothing makes the browser average every pixel of a picture drawn small, where the default
 * reads four and skips the rest (#1441). A resized canvas forgets it, so each draw asks.
 */
@JsFun(
    """(s, sl, st, sw, sh, dl, dt, dw, dh, cx, cy, rot, mirror, dim) => {
      const g = s.ctx, c = s.canvas;
      g.setTransform(1, 0, 0, 1, 0, 0);
      g.clearRect(0, 0, c.width, c.height);
      if (rot !== 0) { g.translate(cx, cy); g.rotate(rot * Math.PI / 180); g.translate(-cx, -cy); }
      if (mirror) { g.translate(cx, cy); g.scale(-1, 1); g.translate(-cx, -cy); }
      g.imageSmoothingQuality = 'high';
      g.drawImage(s.stage, sl, st, sw, sh, dl, dt, dw, dh);
      if (dim < 1) { g.globalAlpha = 1 - dim; g.fillStyle = '#000'; g.fillRect(dl, dt, dw, dh); g.globalAlpha = 1; }
      g.setTransform(1, 0, 0, 1, 0, 0);
    }""",
)
private external fun webDrawStage(
    state: JsAny,
    sourceLeft: Int,
    sourceTop: Int,
    sourceWidth: Int,
    sourceHeight: Int,
    drawLeft: Float,
    drawTop: Float,
    drawWidth: Float,
    drawHeight: Float,
    centerX: Float,
    centerY: Float,
    rotation: Int,
    mirrored: Boolean,
    dim: Float,
)

@JsFun("(s) => { const g = s.ctx; g.setTransform(1, 0, 0, 1, 0, 0); g.clearRect(0, 0, s.canvas.width, s.canvas.height); }")
private external fun webClearCanvas(state: JsAny)

@JsFun("(s, w, h) => { if (s.canvas.width !== w) s.canvas.width = w; if (s.canvas.height !== h) s.canvas.height = h; }")
private external fun webResizeCanvas(state: JsAny, width: Int, height: Int)

@JsFun("(s, n) => { s.overlay = []; s.pending = null; }")
private external fun webBeginOverlay(state: JsAny, count: Int)

@JsFun(
    """(w, h) => {
      const c = (typeof OffscreenCanvas !== 'undefined') ? new OffscreenCanvas(w, h)
              : (typeof document !== 'undefined') ? Object.assign(document.createElement('canvas'), { width: w, height: h })
              : null;
      if (!c) return null;
      const g = c.getContext('2d');
      if (!g) return null;
      return { canvas: c, ctx: g, image: g.createImageData(w, h) };
    }""",
)
private external fun webOverlayImage(width: Int, height: Int): JsAny?

/**
 * The premultiplied RGBA of [bitmap] as a JavaScript `Uint8Array`: the typesetter's own array when
 * it has one (#898), and otherwise the Kotlin bytes, crossed once as a Latin-1 string.
 */
private fun overlayPixels(bitmap: RgbaBitmap): JsAny {
    (bitmap.source as? WebRgbaPixels)?.let { return it.array }
    val bytes = bitmap.width * bitmap.height * 4
    val packed = StringBuilder(bytes)
    val pixels = bitmap.pixels
    for (index in 0 until bytes) packed.append((pixels[index].toInt() and 0xFF).toChar())
    return webBytesOfLatin1(packed.toString())
}

// Latin-1 by construction: every byte is one code unit below 0x100, so no encoding step can touch it.
@JsFun("(s) => { const a = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) a[i] = s.charCodeAt(i); return a; }")
private external fun webBytesOfLatin1(packed: String): JsAny

@JsFun("(h) => h.image.data")
private external fun webImageData(handle: JsAny): JsAny

/**
 * Premultiplied RGBA [source] into [destination] as straight alpha, which is what an `ImageData`
 * holds (#607). Each colour is divided by its alpha and rounded to the nearest, and a pixel with no
 * alpha is zero. Without this `putImageData` multiplies by the alpha a second time, and every soft
 * edge of a subtitle draws too dark.
 */
@JsFun(
    """(a, d) => {
      const n = Math.min(a.length, d.length) & ~3;
      for (let i = 0; i < n; i += 4) {
        const al = a[i + 3];
        for (let c = 0; c < 3; c++) {
          const v = a[i + c];
          d[i + c] = al === 255 ? v : al === 0 ? 0 : Math.min(255, Math.floor((v * 255 + (al >> 1)) / al));
        }
        d[i + 3] = al;
      }
    }""",
)
internal external fun webStraightAlphaInto(source: JsAny, destination: JsAny)

/**
 * One byte of [coverage] for each pixel into [destination], through the 256 premultiplied colours of
 * [palette] (#1378). The colours are made straight first, so a pixel gets the bytes that
 * [webStraightAlphaInto] gives for the same image as RGBA. A 2D canvas takes no image of one channel.
 */
@JsFun(
    """(coverage, palette, d) => {
      const n = Math.min(coverage.length, d.length >> 2);
      for (let i = 0; i < 1024; i += 4) {
        const al = palette[i + 3];
        for (let c = 0; c < 3; c++) {
          const v = palette[i + c];
          palette[i + c] = al === 255 ? v : al === 0 ? 0 : Math.min(255, Math.floor((v * 255 + (al >> 1)) / al));
        }
      }
      const colors = new Uint32Array(palette.buffer), out = new Uint32Array(d.buffer, d.byteOffset, n);
      for (let i = 0; i < n; i++) out[i] = colors[coverage[i]];
    }""",
)
private external fun webCoverageInto(coverage: JsAny, palette: JsAny, destination: JsAny)

// The canvas keeps the pixels, so the copy they came in goes.
@JsFun("(h) => { h.ctx.putImageData(h.image, 0, 0); h.image = null; }")
private external fun webPutImage(handle: JsAny)

@JsFun("(s, h, x, y) => { if (h) s.overlay.push({ canvas: h.canvas, x: x, y: y }); }")
private external fun webOverlayCommit(state: JsAny, handle: JsAny?, x: Int, y: Int)

/** Over the picture, untransformed, with the overlay's viewport scaled onto the whole canvas. */
@JsFun(
    """(s, sx, sy) => {
      const g = s.ctx;
      g.setTransform(1, 0, 0, 1, 0, 0);
      for (const o of s.overlay) g.drawImage(o.canvas, o.x * sx, o.y * sy, o.canvas.width * sx, o.canvas.height * sy);
    }""",
)
private external fun webPaintOverlay(state: JsAny, scaleX: Float, scaleY: Float)

@JsFun("(s) => { s.overlay = []; }")
private external fun webClearOverlay(state: JsAny)

@JsFun("(s) => { s.overlay = []; s.stage = null; s.sctx = null; s.image = null; s.small = null; s.sample = null; s.colours = null; s.w = 0; s.h = 0; s.cells = null; s.cellBytes = null; }")
private external fun webReleaseState(state: JsAny)

/** How long with no frame before a new cue is drawn over the held picture instead of with the next one. */
private val OVERLAY_ALONE_AFTER = 200.milliseconds
