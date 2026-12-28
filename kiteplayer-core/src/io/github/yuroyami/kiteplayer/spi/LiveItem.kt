package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIoResolver
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * What an item says of being live, for the reader that opens it (#1893): [io.github.yuroyami.kiteplayer.MediaItem.isLive]
 * and how long a silence of its server is waited for, with [Long.MAX_VALUE] for no limit.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public class LiveItem(public val isLive: Boolean?, public val silenceMicros: Long) : AbstractCoroutineContextElement(LiveItem) {
    /** The key of the coroutine context. */
    public companion object Key : CoroutineContext.Key<LiveItem>
}

/**
 * Runs [block], in which [currentLiveItem] answers [item]. The engine calls a [MediaIoResolver] in it.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun <T> withLiveItem(item: LiveItem, block: suspend () -> T): T = withContext(item) { block() }

/**
 * What the item that opens says of being live, or null when it says nothing.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun currentLiveItem(): LiveItem? = currentCoroutineContext()[LiveItem]?.takeIf { it.isLive != null }
