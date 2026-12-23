package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable

/**
 * Answers, whenever it is asked, whether a screen reader that explores the screen runs, under which
 * the controls stay (#1367). Always false on a platform that does not say.
 */
@Composable
internal expect fun rememberScreenReaderCheck(): () -> Boolean

/** Calls [onBack] for the back gesture and the back button of the system while this is shown. */
@Composable
internal expect fun BackCloses(onBack: () -> Unit)
