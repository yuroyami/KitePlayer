@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/**
 * A network that a steering file makes from one the stream has, by rules that rewrite its addresses (#1583): the
 * `PATHWAY-CLONES` of HLS and DASH.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class PathwayClone(
    public val id: String,
    /** The network it is made from: one of the stream, or a clone before it in the file. */
    public val base: String,
    private val host: String?,
    /** The query values to set, in the order of their names. */
    private val params: List<Pair<String, String>>,
    /** The addresses of whole playlists, by `STABLE-VARIANT-ID` and by `STABLE-RENDITION-ID`. */
    private val variants: Map<String, String> = emptyMap(),
    private val renditions: Map<String, String> = emptyMap(),
) {
    /** The address on this network of what its base has at [address]. */
    public fun address(address: String): String = withQuery(withHost(address))

    /** [address] for a playlist whose stable id is [stableId], which the file may name an address for. */
    public fun playlist(address: String, stableId: String?, rendition: Boolean): String =
        stableId?.let { (if (rendition) renditions else variants)[it] } ?: address(address)

    /** [address] with the query values of this network, each in the place of one of the same name. */
    public fun withQuery(address: String): String {
        if (params.isEmpty()) return address
        val bare = address.substringBefore('#')
        val names = params.mapTo(HashSet()) { it.first }
        val kept = bare.substringAfter('?', "").split('&').filter { it.isNotEmpty() && it.substringBefore('=') !in names }
        return bare.substringBefore('?') + "?" + (kept + params.map { "${it.first}=${it.second}" }).joinToString("&")
    }

    /** A login in the address belongs to the host it was written for, so it does not go along. A port does, unless [host] has one. */
    private fun withHost(address: String): String {
        val start = address.indexOf("://") + 3
        if (host == null || start < 3) return address
        val end = address.indexOfAny(charArrayOf('/', '?', '#'), start).let { if (it < 0) address.length else it }
        val server = address.substring(start, end).substringAfterLast('@')
        return address.substring(0, start) + host + (if (portOf(host).isEmpty()) portOf(server) else "") + address.substring(end)
    }

    private fun portOf(server: String): String = server.substringAfterLast(']').let { if (':' in it) ":" + it.substringAfterLast(':') else "" }

    override fun equals(other: Any?): Boolean = other is PathwayClone && id == other.id && base == other.base && host == other.host &&
        params == other.params && variants == other.variants && renditions == other.renditions

    override fun hashCode(): Int = 31 * id.hashCode() + params.hashCode()
}

/** The clones that a steering file lists, in its order. One that says too little, or names no possible host, is left out. */
internal fun parsePathwayClones(listed: Any?): List<PathwayClone> = (listed as? List<*>).orEmpty().take(MAX_CLONES).mapNotNull { entry ->
    val clone = entry as? Map<*, *> ?: return@mapNotNull null
    val rules = clone["URI-REPLACEMENT"] as? Map<*, *> ?: return@mapNotNull null
    val host = rules["HOST"]
    if (host != null && (host !is String || host.isEmpty() || host.any { it <= ' ' || it in "/?#@\\" })) return@mapNotNull null
    PathwayClone(
        id = (clone["ID"] as? String)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null,
        base = clone["BASE-ID"] as? String ?: return@mapNotNull null,
        host = host,
        params = texts(rules["PARAMS"]).filter { (name, value) -> name.isNotEmpty() && (name + value).none { it <= ' ' || it in "&#" } }
            .toList().sortedBy { it.first },
        variants = texts(rules["PER-VARIANT-URIS"]).filterValues { "://" in it },
        renditions = texts(rules["PER-RENDITION-URIS"]).filterValues { "://" in it },
    )
}

private fun texts(of: Any?): Map<String, String> = (of as? Map<*, *>).orEmpty().entries
    .mapNotNull { (key, value) -> if (key is String && value is String) key to value else null }.toMap()

/** More networks than any service has. */
private const val MAX_CLONES = 64
