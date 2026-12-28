package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.input.pointer.PointerIcon

/** iPadOS hides a pointer that rests by itself. */
internal actual val HiddenPointer: PointerIcon = PointerIcon.Default

internal actual val WheelScrollsPage: Boolean = false

/** Points, as a drag on a trackpad moves them. */
internal actual val WheelNotch: Float = 50f
