package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable

/** Java has no way to ask that works for each screen reader. */
@Composable
internal actual fun rememberScreenReaderCheck(): () -> Boolean = { false }

/** There is no back button here; Escape closes a menu. */
@Composable
internal actual fun BackCloses(onBack: () -> Unit) = Unit
