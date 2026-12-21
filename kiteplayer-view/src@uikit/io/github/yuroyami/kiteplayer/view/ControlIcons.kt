@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kitecanvas.pixels.toCGImage
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGImageRelease
import platform.UIKit.UIImage
import platform.UIKit.UIImageOrientation
import platform.UIKit.UIImageRenderingMode
import platform.UIKit.UIScreen
import kotlin.math.roundToInt

/** The drawn icons as template images, shared by every control on the main thread. */
private val iconImages = ControlIconCache { pixels ->
    val image = pixels.toCGImage(interpolate = true)
    try {
        val scale = UIScreen.mainScreen.scale
        UIImage.imageWithCGImage(image, scale, UIImageOrientation.UIImageOrientationUp)
            .imageWithRenderingMode(UIImageRenderingMode.UIImageRenderingModeAlwaysTemplate)
    } finally {
        // The UIImage keeps its own reference.
        CGImageRelease(image)
    }
}

/**
 * An icon [side] points square as a template image, which a button tints. It is drawn at the pixels
 * of the main screen and is never flipped for a right-to-left layout.
 */
internal fun iconImage(icon: List<IconLayer>, side: Double = 24.0): UIImage =
    iconImages.get(icon, (side * UIScreen.mainScreen.scale).roundToInt().coerceAtLeast(1), WHITE)

private const val WHITE = 0xFFFFFFFF.toInt()
