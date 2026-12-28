package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.input.pointer.PointerIcon
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

internal actual val HiddenPointer: PointerIcon by lazy {
    if (GraphicsEnvironment.isHeadless()) return@lazy PointerIcon.Default
    PointerIcon(Toolkit.getDefaultToolkit().createCustomCursor(BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), Point(0, 0), "hidden"))
}

internal actual val WheelScrollsPage: Boolean = false

internal actual val WheelNotch: Float = 1f
