package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable

/** Compose for macOS gives no way to ask. */
@Composable
internal actual fun rememberScreenReaderCheck(): () -> Boolean = { false }

/** There is no back button here; Escape closes a menu. */
@Composable
internal actual fun BackCloses(onBack: () -> Unit) = Unit
