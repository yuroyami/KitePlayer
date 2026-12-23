package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.VideoTransform

/*
 * The framing law for the UIKit and AppKit CPU fallbacks; adjustRgba is their picture controls.
 *
 * Both fallbacks draw with Core Graphics rather than a shader, so the same law the Metal path
 * packs into uniforms is written here once for Core Graphics rectangles. These
 * fallbacks are the correctness reference the Metal renderer is checked against.
 */

/**
 * The width the picture is PRESENTED at, once [VideoTransform.aspectOverride] has had its say.
 *
 * [presentedWidth] and [presentedHeight] are the picture's own presented size, pixel aspect and
 * rotation already folded in, which is the same point in the order the Metal geometry uses.
 */
internal fun framedPresentedWidth(
    presentedWidth: Int,
    presentedHeight: Int,
    transform: VideoTransform,
): Int {
    val aspect = transform.aspectOverride?.takeIf { it > 0f && it.isFinite() } ?: return presentedWidth
    val forced = (presentedHeight.toDouble() * aspect + 0.5).toInt()
    return forced.coerceIn(1, Int.MAX_VALUE)
}

/** True when the framing needs the drawing pass rather than only a different presented size. */
internal fun VideoTransform.needsDrawingPass(): Boolean =
    zoom != 1f || panX != 0f || panY != 0f

/**
 * Zoom and pan as a Core Graphics translate-then-scale over a canvas of [canvasWidth] by
 * [canvasHeight], returned as `[translateX, translateY, scale]`.
 *
 * Core Graphics applies the LAST concatenation to the point first, so a caller concatenates this
 * translate, then this scale, then its rotation: the rotated picture is magnified about the
 * canvas centre and then moved by a fraction of its own drawn size. Pan is positive-down while
 * Core Graphics y grows upward, hence the sign.
 */
internal fun framingConcat(
    canvasWidth: Int,
    canvasHeight: Int,
    transform: VideoTransform,
): DoubleArray {
    val zoom = transform.zoom.takeIf { it > 0f && it.isFinite() }?.toDouble() ?: 1.0
    val drawnWidth = canvasWidth * zoom
    val drawnHeight = canvasHeight * zoom
    val x = (canvasWidth - drawnWidth) / 2.0 + transform.panX * drawnWidth
    val y = (canvasHeight - drawnHeight) / 2.0 - transform.panY * drawnHeight
    return doubleArrayOf(x, y, zoom)
}
