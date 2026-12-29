package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.VideoFrame

/**
 * A screenshot: the newest presented frame, plane-copied at the moment of presentation,
 * owned outright by the caller. This is the documented use of [SoftwareReadableFrame]: every
 * plane here is a copy taken before the renderer took ownership, so nothing the decoder or the
 * renderer does afterwards can touch it, and [close] has nothing to release.
 *
 * ## These pixels are DECODED, not colour managed
 *
 * The engine's display paths roll HDR off to standard dynamic range before you see it, and they
 * say so with [PlaybackWarning.HdrToneMapped]. **A captured frame has had none of that done to
 * it.** Its samples carry the source's own transfer function, so a PQ or HLG capture converted
 * naively as if it were SDR shows flat highlights and reads dull. [colorSpace] carries what it
 * actually is; convert accordingly. No warning during playback says so, because this concerns only
 * a caller that does its own conversion.
 *
 * [KitePlayer.captureView] takes the same planes and adds [view], which says how the screen drew them.
 */
public class CapturedFrame internal constructor(
    override val pts: Pts,
    override val size: VideoSize,
    override val pixelFormat: PlayerPixelFormat,
    override val colorSpace: ColorSpaceInfo,
    override val rotationDegrees: Int,
    override val mirrored: Boolean,
    override val generation: Generation,
    private val strides: IntArray,
    private val heights: IntArray,
    private val planes: Array<ByteArray>,
    /**
     * The subtitles that were on screen, laid out for THIS frame's own size after its [crop] and
     * turned by [rotationDegrees], or null. Turn and mirror the planes as the frame says, then draw
     * these on top, as the screen did (#428).
     *
     * Null when the capture did not ask for them and when nothing was showing. Laid out for the
     * frame rather than for the screen because a screenshot is the frame's size, not the phone's:
     * reusing the on-screen overlay would put the text wherever it happened to sit on a display of
     * a different shape.
     */
    public val overlay: io.github.yuroyami.kiteplayer.spi.SubtitleOverlay? = null,
    /**
     * The container's crop of the presented frame, or null (#497). The planes hold the whole
     * stored picture, as they do for a turned one, so a caller that converts them shows only what
     * the crop leaves, as the screen did.
     */
    override val crop: PictureCrop? = null,
    /** How the screen showed this picture, when [KitePlayer.captureView] took it, or null (#1658). The planes are the whole picture. */
    public val view: CapturedView? = null,
) : SoftwareReadableFrame {

    init {
        // The geometry comes from a BACKEND, not from a caller, so these are checks on the
        // decoder rather than on the application. A stride or height that is zero or negative
        // reached ByteArray() as a size and died there with NegativeArraySizeException, naming
        // nothing; a plane shorter than its own geometry claims would have been read past its end
        // by any consumer that trusted planeStride and planeHeight, which is what they are for.
        require(strides.size == planes.size && heights.size == planes.size) {
            "plane geometry disagrees: ${strides.size} strides, ${heights.size} heights, " +
                "${planes.size} planes"
        }
        for (index in planes.indices) {
            require(strides[index] > 0 && heights[index] > 0) {
                "plane $index has non-positive geometry ${strides[index]}x${heights[index]}"
            }
            val needed = strides[index].toLong() * heights[index].toLong()
            require(planes[index].size >= needed) {
                "plane $index holds ${planes[index].size} bytes but its geometry " +
                    "${strides[index]}x${heights[index]} needs $needed"
            }
        }
    }

    override val duration: Pts? = null
    override val hardwareSurface: HwSurfaceKind? = null
    override val planeCount: Int get() = planes.size

    override fun planeStride(index: Int): Int = strides[index]
    override fun planeHeight(index: Int): Int = heights[index]

    override fun copyPlane(index: Int, into: ByteArray, offset: Int) {
        val plane = planes[index]
        // Named rather than an IndexOutOfBounds from inside copyInto: the caller sized a buffer
        // and this says by how much it was wrong.
        require(offset >= 0 && into.size - offset >= plane.size) {
            "plane $index needs ${plane.size} bytes at offset $offset, but the destination holds " +
                "${into.size}"
        }
        plane.copyInto(into, destinationOffset = offset)
    }

    /** The copies are plain arrays; there is nothing to release. */
    override fun close(): Unit = Unit

    /** What the engine sampled beside the copy, read once by the capture that asked (#73). Not part of the picture. */
    internal var moment: Any? = null

    /** The same picture for another caller, with planes of its own. */
    internal fun again(): CapturedFrame = CapturedFrame(
        pts, size, pixelFormat, colorSpace, rotationDegrees, mirrored, generation, strides, heights,
        Array(planes.size) { planes[it].copyOf() }, overlay, crop, view,
    )

    internal companion object {
        /**
         * Copies [frame]'s planes, or refuses typed when the frame keeps its pixels somewhere a
         * CPU cannot read (a direct hardware frame with no software twin).
         */
        fun of(frame: VideoFrame): CapturedFrame {
            val readable = frame as? SoftwareReadableFrame ?: throw UnsupportedOperationException(
                "the presented frame is hardware-opaque (${frame.pixelFormat}, " +
                    "${frame.hardwareSurface}); capture needs a frame with readable planes, " +
                    "which the software and download decode paths produce",
            )
            val count = readable.planeCount
            require(count > 0) { "a readable frame reported $count planes" }
            val strides = IntArray(count) { readable.planeStride(it) }
            val heights = IntArray(count) { readable.planeHeight(it) }
            val planes = Array(count) { index ->
                // Checked BEFORE the allocation, so a backend reporting nonsense is named here
                // rather than dying inside ByteArray() with a size it will not print.
                val stride = strides[index]
                val height = heights[index]
                require(stride > 0 && height > 0) {
                    "the frame reports plane $index as ${stride}x$height, which cannot be copied"
                }
                val bytes = stride.toLong() * height.toLong()
                require(bytes <= Int.MAX_VALUE) {
                    "plane $index would need $bytes bytes, which no array can hold"
                }
                ByteArray(bytes.toInt()).also { readable.copyPlane(index, it) }
            }
            return CapturedFrame(
                pts = frame.pts,
                size = frame.size,
                // The planes' own format: a hardware frame read through a downloaded copy is
                // Opaque as a frame and NV12 or P010 as planes.
                pixelFormat = readable.planeFormat,
                colorSpace = frame.colorSpace,
                rotationDegrees = frame.rotationDegrees,
                mirrored = frame.mirrored,
                generation = frame.generation,
                strides = strides,
                heights = heights,
                planes = planes,
                crop = frame.crop,
            )
        }
    }

    /**
     * The same pixels as [transform] shows them (#428): its turn and mirrors folded into the frame's
     * own, so a capture is the picture the viewer sees. Shares the plane arrays; nothing is copied.
     */
    internal fun turnedBy(transform: VideoTransform): CapturedFrame {
        if (!transform.turnsOrMirrors) return this
        val shown = transform.orient(rotationDegrees, mirrored)
        return CapturedFrame(
            pts = pts,
            size = size,
            pixelFormat = pixelFormat,
            colorSpace = colorSpace,
            rotationDegrees = shown.rotationDegrees,
            mirrored = shown.mirrored,
            generation = generation,
            strides = strides,
            heights = heights,
            planes = planes,
            overlay = overlay,
            crop = crop,
            view = view,
        )
    }

    /** The same pixels with [overlay] attached. Shares the plane arrays; nothing is copied. */
    internal fun withOverlay(overlay: io.github.yuroyami.kiteplayer.spi.SubtitleOverlay?): CapturedFrame =
        CapturedFrame(
            pts = pts,
            size = size,
            pixelFormat = pixelFormat,
            colorSpace = colorSpace,
            rotationDegrees = rotationDegrees,
            mirrored = mirrored,
            generation = generation,
            strides = strides,
            heights = heights,
            planes = planes,
            overlay = overlay,
            crop = crop,
            view = view,
        )

    /** The same pixels with [view] to draw them by. Shares the plane arrays; nothing is copied. */
    internal fun shownAs(view: CapturedView): CapturedFrame =
        CapturedFrame(pts, size, pixelFormat, colorSpace, rotationDegrees, mirrored, generation, strides, heights, planes, overlay, crop, view)
}
