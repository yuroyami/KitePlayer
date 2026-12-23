package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import io.github.yuroyami.kitecanvas.pixels.AlphaKind
import io.github.yuroyami.kitecanvas.pixels.ExperimentalKiteCanvasApi
import io.github.yuroyami.kitecanvas.pixels.PixelBuffer
import io.github.yuroyami.kitecanvas.pixels.PixelLayout
import io.github.yuroyami.kitecanvas.pixels.compose.LiveImage
import io.github.yuroyami.kitecanvas.pixels.compose.toImageBitmap
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer

/**
 * A drawable image and its lease. [image] is read in the draw phase: a live image installs its
 * newest pixels on that read.
 */
internal class FrameImage(
    private val source: () -> ImageBitmap,
    val requiresCommitFence: Boolean = false,
    val release: () -> Unit = {},
) {
    constructor(image: ImageBitmap, requiresCommitFence: Boolean = false, release: () -> Unit = {}) :
        this({ image }, requiresCommitFence, release)

    val image: ImageBitmap get() = source()
}

/**
 * Builds drawable images from tightly packed RGBA bytes, one byte per component, no row padding.
 *
 * Every `imageFor` call comes from the renderer's single worker thread. [release] is called by
 * the renderer's close AFTER that worker has been joined, so the two never race; the join is the
 * happens-before edge.
 */
internal expect class FrameImagePool() {
    fun imageFor(rgba: ByteArray, width: Int, height: Int): FrameImage
    fun release()
}

/**
 * The software frames of one renderer as two opaque live images of the frame size, written in turn.
 *
 * The worker copies a frame into the image that the published frame does not show, and the draw
 * installs it. So a frame always draws its own pixels with its own dim, crop and turn: with one
 * image, a draw could show the next frame's pixels under this frame's facts. Two images cost one
 * frame of memory and no allocation per frame. A new frame size makes two new images.
 *
 * The first picture of a size, and one that comes [STILL_AFTER_NANOS] after the last, gets a plain
 * image instead. A cover is one such picture for a whole song, and two live images of it with their
 * two buffers each would hold four more copies (#1442).
 */
@OptIn(ExperimentalKiteCanvasApi::class)
internal class LiveFrames(private val nanos: () -> Long = monotonicNanos()) {
    private var images: Array<LiveImage>? = null
    private var next = 0
    private var lastSize: Pair<Int, Int>? = null
    private var lastNanos = 0L

    /** Whether live images are held now. */
    internal val holdsLiveImages: Boolean get() = images != null

    fun imageFor(rgba: ByteArray, width: Int, height: Int): FrameImage {
        val size = width to height
        val now = nanos()
        val still = size != lastSize || now - lastNanos >= STILL_AFTER_NANOS
        lastSize = size
        lastNanos = now
        val pixels = PixelBuffer.ofBytes(rgba, width, height, PixelLayout.RgbaBytes, AlphaKind.Opaque)
        if (still) {
            images = null
            return FrameImage(pixels.toImageBitmap())
        }
        val pair = images?.takeIf { it[0].width == width && it[0].height == height }
            ?: Array(2) { LiveImage(width, height, opaque = true) }.also {
                images = it
                next = 0
            }
        val live = pair[next]
        next = 1 - next
        live.write(pixels)
        return FrameImage({ live.bitmap })
    }

    fun release() {
        images = null
    }
}

/**
 * One renderer's frame converter and what it holds. The renderer calls [toRgba] from its one
 * worker, and calls [close] once on that worker after the last conversion.
 */
internal class FrameConverter(
    val toRgba: (VideoFrame) -> ByteArray,
    val close: () -> Unit = {},
    /** Lets go of the arrays kept for the next frame, on the worker, after a still picture (#1442). */
    val trim: () -> Unit = {},
)

/**
 * The converter one renderer uses. It turns a frame from the aggregate's own FFmpeg backend into
 * tightly packed RGBA. A frame from any other backend is refused with [UnsupportedFrameType], which
 * the renderer reports once and then stops attempting, exactly like the platform views' converter
 * seams.
 *
 * The renderer calls the converter from its one worker and builds the image before the next call,
 * and every image builder copies the bytes. A target whose converter can reuse its arrays keeps
 * them in the converter, so it allocates them once per renderer rather than once per frame.
 */
internal expect fun kiteCodecRgbaConverter(): FrameConverter

/** Whether the converter of [kiteCodecRgbaConverter] rolls [frame]'s HDR off to SDR. */
internal expect fun kiteCodecToneMaps(frame: VideoFrame): Boolean

/**
 * Builds a PREMULTIPLIED-alpha image for a subtitle overlay. A separate builder from
 * [FrameImagePool] on purpose: frames are opaque and pooled,
 * overlays carry alpha, change about once a second, and pooling them would hand the draw phase
 * a bitmap the next cue overwrites.
 */
internal fun overlayImageBitmap(rgba: ByteArray, width: Int, height: Int): ImageBitmap =
    PixelBuffer.ofBytes(rgba, width, height, PixelLayout.RgbaBytes, AlphaKind.Premultiplied).toImageBitmap()

/**
 * Builds an image of one byte of coverage for each pixel, a quarter of the size of
 * [overlayImageBitmap]'s (#1378). It has no colour of its own: the draw tints it.
 */
internal expect fun coverageImageBitmap(coverage: ByteArray, width: Int, height: Int): ImageBitmap

/** A platform renderer that can publish GPU-native images into the software renderer's state slot. */
internal interface KiteVideoHardwareRenderer : VideoRenderer {
    val presentedFrames: Long
    val supersededFrames: Long
    val failedFrames: Long
}

/** Records a platform proof that a frame is no longer sampled by the asynchronous UI renderer. */
internal interface KiteVideoFrameCommitter {
    /** True only when this exact Compose node can obtain a completion proof for hardware images. */
    val canDrawCommitFencedFrames: Boolean

    fun frameRecorded(frame: KiteVideoFrame?)
}

/** The frame-commit implementation bound to the platform view hosting [KiteVideo]. */
@Composable
internal expect fun rememberKiteVideoFrameCommitter(state: KiteVideoState): KiteVideoFrameCommitter
