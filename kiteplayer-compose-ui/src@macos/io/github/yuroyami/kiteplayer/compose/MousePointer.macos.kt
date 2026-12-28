package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.input.pointer.PointerIcon

/** Compose for macOS gives no pointer with nothing in it. */
internal actual val HiddenPointer: PointerIcon = PointerIcon.Default

internal actual val WheelScrollsPage: Boolean = false

internal actual val WheelNotch: Float = 1f
