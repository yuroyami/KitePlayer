package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.DrmConfig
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
 * The keys of one protected item, which the engine passes to every open of it in
 * [OpenContext.itemKeys].
 *
 * A key id is 32 lower case hexadecimal digits without dashes, and so is a key. The keys are
 * secrets: a reader or a backend never puts one in a log, a warning or an exception, and
 * [toString] says only how many there are.
 */
public interface ItemKeys {
    /** The keys that are here now, by key id. Reading them waits for nothing. */
    public val known: Map<String, String>

    /**
     * The keys for [keyIds], by key id, without the ids that nobody has a key for. Call it as soon as
     * the media names an id, such as in a manifest or an initialization segment. It may wait for a
     * server, so never call it from a thread that must not wait.
     */
    public suspend fun keysFor(keyIds: Collection<String>): Map<String, String>
}

/**
 * The keys that [drm] gives, or null when it gives none.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun itemKeysOf(drm: DrmConfig?): ItemKeys? =
    // The app may write an id with dashes and capitals, and media names it in one spelling.
    drm?.keys?.takeIf { it.isNotEmpty() }?.let { keys ->
        GivenKeys(keys.entries.associate { (id, key) -> id.replace("-", "").lowercase() to key.lowercase() })
    }

/**
 * Runs [block], in which [currentItemKeys] answers [keys]. The engine calls a [MediaIoResolver] in it, so
 * that the keys reach a resolver of this project through one that an app wraps around it.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun <T> withItemKeys(keys: ItemKeys?, block: suspend () -> T): T =
    withContext(CarriedKeys(keys)) { block() }

/**
 * The keys of the item whose address is being resolved, or null for none (#1514). The reader of a DASH
 * manifest offers only what they open.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun currentItemKeys(): ItemKeys? = currentCoroutineContext()[CarriedKeys]?.keys

private class CarriedKeys(val keys: ItemKeys?) : AbstractCoroutineContextElement(CarriedKeys) {
    companion object Key : CoroutineContext.Key<CarriedKeys>
}

/** The keys the app gave with the item. Nobody is asked for another one. */
private class GivenKeys(override val known: Map<String, String>) : ItemKeys {
    override suspend fun keysFor(keyIds: Collection<String>): Map<String, String> = known.filterKeys { it in keyIds }

    override fun equals(other: Any?): Boolean = other is GivenKeys && known == other.known
    override fun hashCode(): Int = known.hashCode()
    override fun toString(): String = "ItemKeys(${known.size})"
}
