package io.github.yuroyami.kiteplayer.internal

import kotlinx.atomicfu.atomic

/** The speed last measured on each kind of network, in bits per second, for as long as the app runs (#1694). Safe from any thread. */
internal class NetworkSpeeds {
    private val free = atomic(UNKNOWN)
    private val metered = atomic(UNKNOWN)

    /** The network that costs by the amount when [costs], or the other one, carried [bitsPerSecond]. */
    fun note(costs: Boolean, bitsPerSecond: Long) {
        if (bitsPerSecond > 0) (if (costs) metered else free).value = bitsPerSecond
    }

    fun of(costs: Boolean): Long? = (if (costs) metered else free).value.takeIf { it != UNKNOWN }

    companion object {
        /** The one that every player of the app shares. */
        val ofThisRun = NetworkSpeeds()

        private const val UNKNOWN = -1L
    }
}

/** Whether [uri] is on a server that a network lies in front of: not a file, and not a server on this device. */
internal fun isBehindNetwork(uri: String): Boolean {
    val scheme = uri.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return false
    val authority = uri.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }.substringAfterLast('@')
    if (authority.startsWith("[")) return authority.substringBefore(']').drop(1) != "::1"
    val host = authority.substringBefore(':').lowercase()
    return host != "localhost" && !host.endsWith(".localhost") && !host.startsWith("127.")
}

/** As [isBehindNetwork], and true for the name of a page or a film that the app looks up before it opens. */
internal fun mayBeBehindNetwork(uri: String): Boolean =
    isBehindNetwork(uri) || uri.substringBefore("://", "file").lowercase() !in setOf("file", "content", "blob", "http", "https")
