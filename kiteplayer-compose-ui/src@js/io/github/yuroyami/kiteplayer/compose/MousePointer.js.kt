@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.fromKeyword

internal actual val HiddenPointer: PointerIcon = PointerIcon.fromKeyword("none")

internal actual val WheelScrollsPage: Boolean = true

/** A browser reports pixels, about a hundred for a notch. */
internal actual val WheelNotch: Float = 100f
