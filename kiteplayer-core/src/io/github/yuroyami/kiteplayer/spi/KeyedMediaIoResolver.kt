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
 *
 * Only the member is hidden from Swift. Kotlin/Native refuses a visible class, such as the resolver
 * of `kiteplayer-network`, under a hidden interface.
 */
@KitePlayerInternalApi
public interface KeyedMediaIoResolver : MediaIoResolver {
    /** The reader for [uri], or null for an address it does not take. [itemKeys] are the item's keys, or null for none. */
    @OptIn(ExperimentalObjCRefinement::class)
    @HiddenFromObjC
    public suspend fun resolve(uri: String, headers: Map<String, String>, itemKeys: ItemKeys?): MediaIo?
}
