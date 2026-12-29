package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.currentCoroutineContext

/**
 * What a backend keeps from one open of a live item for the next one, so that both give one moment of the
 * stream the same time, as [PlayerMediaSource.liveWindow] asks. The engine makes one for each item and runs every
 * open of that item in it. Only the backend reads and writes [kept].
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public class LiveMemory : AbstractCoroutineContextElement(LiveMemory) {
    /** The backend's own note, or null before the first open of a live stream. */
    @Volatile
    public var kept: Any? = null

    /** The key of the coroutine context. */
    public companion object Key : CoroutineContext.Key<LiveMemory>
}

/**
 * What the opens of this item keep for each other, or null when the item is opened for something else than to play.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun currentLiveMemory(): LiveMemory? = currentCoroutineContext()[LiveMemory]
