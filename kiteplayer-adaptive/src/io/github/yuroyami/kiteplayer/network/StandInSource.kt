package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaContainer
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * The line of a main playlist that this module wrote for a stream which is no HLS. It names what the stream is. A
 * reader of HLS takes it for a comment.
 */
internal const val STAND_IN_TAG = "#KITEPLAYER-SOURCE:"
internal const val STAND_IN_DASH = "DASH"
internal const val STAND_IN_SMOOTH = "SMOOTH"

/** Which kind of stream the main playlist [text] stands for (#1776). */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun streamKindOf(text: String): MediaContainer = when {
    "\n$STAND_IN_TAG$STAND_IN_DASH\n" in text -> MediaContainer.Dash
    "\n$STAND_IN_TAG$STAND_IN_SMOOTH\n" in text -> MediaContainer.SmoothStreaming
    else -> MediaContainer.Hls
}
