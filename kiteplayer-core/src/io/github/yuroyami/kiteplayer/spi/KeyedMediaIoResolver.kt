package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * A [MediaIoResolver] of this project whose readers need the keys of a protected item, such as the
 * reader of a DASH manifest, which offers only what the keys open (#1514). The engine calls
 * [resolve] with the keys in place of the other two.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public interface KeyedMediaIoResolver : MediaIoResolver {
    /** The reader for [uri], or null for an address it does not take. [itemKeys] are the item's keys, or null for none. */
    public suspend fun resolve(uri: String, headers: Map<String, String>, itemKeys: ItemKeys?): MediaIo?
}
