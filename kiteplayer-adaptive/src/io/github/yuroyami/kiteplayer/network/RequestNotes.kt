@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * Told what the addresses of a DASH or Smooth Streaming presentation are, so that a transport can say so in its requests (#1578).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface RequestNotes {
    /** What the presentation is: `d` for DASH and `s` for Smooth Streaming. Called before any [playlist]. */
    public fun format(format: String)

    /**
     * The media playlist [text] at [address] was written for a track of [kind], which is `v`, `a`, `tt` or `i`. It has [bits] bits
     * per second, and the best of its choices has [topBits].
     */
    public fun playlist(address: String, text: String, kind: String, bits: Long, topBits: Long)

    /** A request of [url] gets what a playlist calls [listed]. */
    public fun same(url: String, listed: String)
}
