@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGLineCap
import platform.CoreGraphics.CGLineJoin
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGSizeMake
import platform.UIKit.UIBezierPath
import platform.UIKit.UIColor
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIImage
import platform.UIKit.UIImageRenderingMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** An icon as a template image, which a button tints. It is never flipped for a right-to-left layout. */
internal fun iconImage(icon: List<IconPath>, side: Double = 24.0): UIImage {
    val scale = side / ControlIconShapes.GRID
    val image = UIGraphicsImageRenderer(size = CGSizeMake(side, side)).imageWithActions { _ ->
        UIColor.whiteColor.set()
        icon.forEach { outline ->
            val path = outline.toBezierPath(scale)
            if (outline.stroked) {
                path.lineWidth = ControlIconShapes.STROKE * scale
                path.lineCapStyle = CGLineCap.kCGLineCapRound
                path.lineJoinStyle = CGLineJoin.kCGLineJoinRound
                path.stroke()
            } else {
                path.usesEvenOddFillRule = outline.evenOdd
                path.fill()
            }
        }
    }
    return image.imageWithRenderingMode(UIImageRenderingMode.UIImageRenderingModeAlwaysTemplate)
}

/** One outline of an icon as a UIKit path, with each grid unit [scale] points long. */
internal fun IconPath.toBezierPath(scale: Double = 1.0): UIBezierPath {
    val path = UIBezierPath()
    for (step in steps) {
        when (step) {
            is IconStep.Move -> path.moveToPoint(CGPointMake(step.x * scale, step.y * scale))
            is IconStep.Line -> path.addLineToPoint(CGPointMake(step.x * scale, step.y * scale))
            IconStep.Close -> path.closePath()
            is IconStep.Arc -> {
                val from = step.start * PI / 180
                val to = (step.start + step.sweep) * PI / 180
                // An arc starts a new piece of outline, so the path first moves to where it begins.
                path.moveToPoint(CGPointMake((step.cx + step.radius * cos(from)) * scale, (step.cy + step.radius * sin(from)) * scale))
                path.addArcWithCenter(
                    CGPointMake(step.cx * scale, step.cy * scale),
                    radius = step.radius * scale,
                    startAngle = from,
                    endAngle = to,
                    clockwise = true,
                )
            }
        }
    }
    return path
}
