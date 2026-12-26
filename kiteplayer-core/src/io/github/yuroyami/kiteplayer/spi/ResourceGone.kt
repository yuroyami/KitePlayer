package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * The cause of a reader's failure when the server answered that it does not have the resource, as with
 * 404 or 410 (#1827). Such an answer comes back the same however often one asks, unlike a network that
 * was lost.
 *
 * A cause and not a supertype, because Kotlin/Native refuses a visible class under a hidden type.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public class ResourceGone : Exception("the server does not have it")
