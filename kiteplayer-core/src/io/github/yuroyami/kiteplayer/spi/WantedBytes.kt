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
 * Runs [block], in which [currentWantedBytes] answers [bytes] for [uri]. The engine calls a [MediaIoResolver] in it
 * for one picture of a large file (#1712), so that the first request asks for that picture and not for the whole
 * file. A resolver that does not look gives a reader of the file, which the engine then seeks.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun <T> withWantedBytes(uri: String, bytes: LongRange?, block: suspend () -> T): T =
    withContext(WantedBytes(uri, bytes)) { block() }

/**
 * The only bytes that will be read of [uri], or null for all of them. A resolver may open another address on its way,
 * such as that of a token, and that one is read whole.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun currentWantedBytes(uri: String): LongRange? =
    currentCoroutineContext()[WantedBytes]?.takeIf { it.uri == uri }?.bytes

private class WantedBytes(val uri: String, val bytes: LongRange?) : AbstractCoroutineContextElement(WantedBytes) {
    companion object Key : CoroutineContext.Key<WantedBytes>
}
