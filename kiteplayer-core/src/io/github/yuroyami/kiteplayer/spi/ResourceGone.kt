package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * A failure of a [MediaIo] that can say whether the server does not have the resource, as with an
 * answer of 404 or 410 (#1827). Such an answer comes back the same however often one asks, unlike a
 * network that was lost.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public interface ResourceGone {
    /** True when the server answered that it does not have the resource. */
    public val gone: Boolean
}
