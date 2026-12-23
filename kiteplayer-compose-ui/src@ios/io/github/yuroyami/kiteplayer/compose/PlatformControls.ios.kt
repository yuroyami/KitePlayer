package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import platform.UIKit.UIAccessibilityIsVoiceOverRunning

@Composable
internal actual fun rememberScreenReaderCheck(): () -> Boolean = { UIAccessibilityIsVoiceOverRunning() }

/** iOS has no back button, and its edge swipe belongs to the screen. */
@Composable
internal actual fun BackCloses(onBack: () -> Unit) = Unit
