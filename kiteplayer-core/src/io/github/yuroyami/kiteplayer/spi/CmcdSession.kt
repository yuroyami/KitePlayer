@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.CmcdConfig
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.currentCoroutineContext

/**
 * What a reader needs to send the data of CTA-5004 with the requests of one item (#1578). The engine sets it around the
 * resolve of the item, and [currentCmcdSession] reads it there.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class CmcdSession(
    public val config: CmcdConfig,
    public val contentId: String?,
    public val sessionId: String,
    /** How the item plays now, or null while another one plays. Called from any thread. */
    public val playback: () -> CmcdPlayback?,
) : AbstractCoroutineContextElement(CmcdSession) {
    /** The key of this element. */
    @HiddenFromObjC
    @KitePlayerInternalApi
    public companion object Key : CoroutineContext.Key<CmcdSession>
}

/**
 * The state of the player as one request is sent.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class CmcdPlayback(
    public val bufferedMicros: Long,
    /** Whether the player waits for data, at the start, after a seek or in a stall. */
    public val isWaiting: Boolean,
    public val speed: Double,
    /** How often playback has stopped for data since the item opened. */
    public val stalls: Long,
)

/** The [CmcdSession] of the item that resolves now, or null when nothing is to be sent. */
@HiddenFromObjC
@KitePlayerInternalApi
public suspend fun currentCmcdSession(): CmcdSession? = currentCoroutineContext()[CmcdSession]
