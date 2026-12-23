package io.github.yuroyami.kiteplayer.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.github.yuroyami.kiteplayer.PictureCrop
import kotlin.math.roundToInt

/**
 * [KiteVideo] wherever a thread can convert: one worker per state turns each frame into an image,
 * and the draw phase below draws that image with Compose's own drawImage.
 *
 * Android API 31+ can use the explicit-Window state overload to keep decoded pixels on the GPU:
 * MediaCodec to external-OES, one RGBA shader blit, then a HardwareBuffer-backed Compose image.
 * Other states and platforms convert in software.
 *
 * Per frame, the UI tree does nothing: the frame state is read only inside the draw phase, so a
 * new frame invalidates drawing alone, never composition or layout.
 */
@Composable
internal actual fun PlatformKiteVideo(state: KiteVideoState, modifier: Modifier) {
    val frameCommitter = rememberKiteVideoFrameCommitter(state)
    val viewportOwner = remember(state) { Any() }
    DisposableEffect(state, viewportOwner) {
        onDispose { state.removeViewport(viewportOwner) }
    }
    Box(
        modifier
            .onSizeChanged { measuredSize ->
                // Compose reports layout size in physical pixels. Pass scale 1 rather than applying
                // density a second time. This callback mutates no Compose state, so the renderer's
                // output-size update cannot feed back into composition or layout.
                state.updateViewport(viewportOwner, measuredSize.width, measuredSize.height)
            }
            .drawBehind {
                // The two sanctioned draw-phase reads (law 1): the frame, and the overlay whose
                // writes arrive only on cue edges. Do not add another.
                val frame = state.acquireFrameForDraw(frameCommitter.canDrawCommitFencedFrames)
                if (frame == null) {
                    frameCommitter.frameRecorded(null)
                    // Audio-only media and the moment before the first frame still show
                    // their subtitles; the picture's absence is not the text's.
                    drawOverlayItems(state)
                    return@drawBehind
                }
                var recorded = false
                try {
                    // The mode, the picture-control filter, the framing and the view into a 360
                    // degree picture are the remaining sanctioned draw-phase reads: all change on a
                    // user's setting or gesture, so their invalidations are rarer than the frame's.
                    val drawn = drawFramePicture(
                        frame = frame,
                        mode = state.scaleMode.value,
                        framing = state.transform.value,
                        sampling = state.filterQuality.value,
                        // The picture controls, on the VIDEO image only: subtitles below
                        // composite unfiltered, exactly like every platform renderer.
                        videoFilter = state.pictureFilterFor(frame),
                        sphere = state.sphere.value,
                        anaglyph = state.anaglyph.value,
                    )
                    if (!drawn) return@drawBehind
                    recorded = true
                } finally {
                    state.frameDrawFinished(frame, recorded)
                    if (recorded) {
                        // A software image carries no ImageReader lease, but its committed display
                        // list is still the proof that an older hardware image is no longer sampled.
                        frameCommitter.frameRecorded(frame.takeIf(KiteVideoFrame::requiresCommitFence))
                    }
                }
                // Subtitles composite above the picture in OUTPUT space, unrotated: overlays are
                // laid out for the output size, the same law the platform renderers obey.
                drawOverlayItems(state)
            },
    )
}

/**
 * Draws [frame]'s picture as the draw phase does. With [sphere] set and a canvas that runs the
 * program, that is the view into the 360 degree picture over the whole area, with no bars, and
 * neither [mode] nor [framing] applies: the view's field of view is its zoom (#460). Otherwise it is
 * the flat picture, where [mode] and [framing] put it. False when the area is empty and nothing was
 * drawn. A function of its own so a test can draw it into a bitmap.
 */
internal fun DrawScope.drawFramePicture(
    frame: KiteVideoFrame,
    mode: io.github.yuroyami.kiteplayer.VideoScale,
    framing: io.github.yuroyami.kiteplayer.VideoTransform,
    sampling: FilterQuality,
    videoFilter: ColorFilter?,
    sphere: SphereView?,
    anaglyph: io.github.yuroyami.kiteplayer.Stereo3dLayout? = null,
): Boolean {
    // The whole stereo picture comes only while an anaglyph is asked for (#697).
    val eyes = anaglyph?.takeIf { anaglyphsDrawable }?.let { anaglyphEyes(it, frame.size, frame.crop) }
    if (sphere != null && size.width >= 1f && size.height >= 1f) {
        val lens = io.github.yuroyami.kiteplayer.spi.SphericalLens(sphere.projection, sphere.view, size.width, size.height)
        // The view maps one eye, the left, onto the sphere: an anaglyph view of one is not drawn yet.
        if (drawSphereView(frame.image, eyes?.left ?: frame.crop, lens, sampling, videoFilter)) return true
    }
    val layout = videoLayout(
        areaWidth = size.width.toInt(),
        areaHeight = size.height.toInt(),
        size = eyes?.shown ?: frame.shownSize,
        rotationDegrees = frame.rotationDegrees,
        mode = mode,
        transform = framing,
        mirrored = frame.mirrored,
    ) ?: return false
    val draw: DrawScope.() -> Unit = {
        if (eyes == null || !drawAnaglyphPicture(frame.image, eyes, layout, layout.mirrored, sampling, videoFilter)) {
            drawVideoPicture(frame.image, layout, layout.mirrored, sampling, videoFilter, frame.crop)
        }
    }
    // Fill overhangs the component by design, and zoom and pan can overhang under any mode: both
    // clip, which keeps the crop inside it. The unzoomed Fit and Stretch never overhang, so they
    // keep the unclipped fast path.
    if (mode == io.github.yuroyami.kiteplayer.VideoScale.Fill || !framing.isIdentity) {
        clipRect { draw() }
    } else {
        draw()
    }
    return true
}

/** The overlay pass, shared by the with-picture and no-picture draws. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawOverlayItems(state: KiteVideoState) {
    val overlay = state.overlay.value ?: return
    val scaleX = size.width / overlay.viewportWidth.coerceAtLeast(1)
    val scaleY = size.height / overlay.viewportHeight.coerceAtLeast(1)
    overlay.items.forEach { item ->
        drawImage(
            image = item.image,
            dstOffset = IntOffset(
                (item.x * scaleX).roundToInt(),
                (item.y * scaleY).roundToInt(),
            ),
            dstSize = IntSize(
                (item.width * scaleX).roundToInt().coerceAtLeast(1),
                (item.height * scaleY).roundToInt().coerceAtLeast(1),
            ),
            colorFilter = item.tint,
            filterQuality = FilterQuality.Low,
        )
    }
}

/**
 * Draws the anaglyph of [image]'s two [eyes] where [layout] says, mirrored and turned as
 * [drawVideoPicture] draws one picture (#697), or answers false when this platform cannot.
 */
internal fun DrawScope.drawAnaglyphPicture(
    image: ImageBitmap,
    eyes: AnaglyphEyes,
    layout: VideoLayout,
    mirrored: Boolean,
    filterQuality: FilterQuality,
    colorFilter: ColorFilter?,
): Boolean {
    val pivot = Offset(layout.centerX, layout.centerY)
    var drawn = false
    val paint: DrawScope.() -> Unit = {
        drawn = drawAnaglyphRect(
            image,
            eyes,
            layout.drawLeft,
            layout.drawTop,
            layout.drawWidth.coerceAtLeast(1f),
            layout.drawHeight.coerceAtLeast(1f),
            filterQuality,
            colorFilter,
        )
    }
    rotate(degrees = layout.rotationDegrees.toFloat(), pivot = pivot) {
        if (mirrored) scale(scaleX = -1f, scaleY = 1f, pivot = pivot) { paint() } else paint()
    }
    return drawn
}

/**
 * Draws [image] where [layout] says: only the part [crop] leaves of it, mirrored left to right
 * first when [mirrored], then turned about the footprint's centre. A function of its own so a test
 * can draw it into a bitmap.
 */
internal fun DrawScope.drawVideoPicture(
    image: ImageBitmap,
    layout: VideoLayout,
    mirrored: Boolean,
    filterQuality: FilterQuality,
    colorFilter: ColorFilter?,
    crop: PictureCrop? = null,
) {
    val pivot = Offset(layout.centerX, layout.centerY)
    val sourceOffset = if (crop == null) IntOffset.Zero else IntOffset(crop.left, crop.top)
    val sourceSize = if (crop == null) {
        IntSize(image.width, image.height)
    } else {
        IntSize(image.width - crop.left - crop.right, image.height - crop.top - crop.bottom)
    }
    val paint: DrawScope.() -> Unit = {
        drawImage(
            image = image,
            srcOffset = sourceOffset,
            srcSize = sourceSize,
            dstOffset = IntOffset(layout.drawLeft.roundToInt(), layout.drawTop.roundToInt()),
            dstSize = IntSize(
                layout.drawWidth.roundToInt().coerceAtLeast(1),
                layout.drawHeight.roundToInt().coerceAtLeast(1),
            ),
            filterQuality = filterQuality,
            colorFilter = colorFilter,
        )
    }
    rotate(degrees = layout.rotationDegrees.toFloat(), pivot = pivot) {
        // Inside the turn, so the mirror applies to the stored picture before the turn does.
        if (mirrored) scale(scaleX = -1f, scaleY = 1f, pivot = pivot) { paint() } else paint()
    }
}
