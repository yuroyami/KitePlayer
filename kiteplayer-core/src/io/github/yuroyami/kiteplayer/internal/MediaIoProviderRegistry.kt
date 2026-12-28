@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.NetworkStatus
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Immutable snapshots keep provider callbacks and suspended opens outside the registration lock. */
internal class MediaIoProviderRegistry {
    private class Entry(val provider: MediaIoResolverProvider) {
        val resolver by lazy { provider.create() }
    }

    private val lock = SynchronizedObject()
    private var entries = emptyMap<String, Entry>()

    fun register(provider: MediaIoResolverProvider) {
        val id = provider.id
        require(id.isNotBlank()) { "a media IO provider needs a stable nonblank identifier" }
        synchronized(lock) {
            val existing = entries[id]
            require(existing == null || existing.provider === provider) {
                "multiple media IO providers registered identifier $id"
            }
            if (existing == null) entries = entries + (id to Entry(provider))
        }
    }

    /**
     * A reader from the first provider that answers [uri], never one that serves local files.
     *
     * With [OpenContext.proxy] set, nothing connects past the proxy (#1005). A scheme in
     * [DIRECT_SCHEMES] fails before any provider is asked. A provider that cannot carry the
     * proxy is never asked through [MediaIoResolverProvider.create]. When no other provider answers,
     * an item of a network scheme fails, naming that provider, and a local item goes to the backend.
     *
     * With [OpenContext.offline] set, an item of the same schemes fails before any provider is asked.
     *
     * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] for an item the proxy
     *   cannot carry, and with [PlaybackError.NotDownloaded] for one an offline player cannot read.
     */
    suspend fun resolve(uri: String, headers: Map<String, String>, context: OpenContext = OpenContext()): MediaIo? {
        if (context.offline) refuseOffline(uri, DIRECT_SCHEMES)
        if (context.proxy == null) return firstAnswer(localFiles = false, uri, headers, context)
        val scheme = schemeOf(uri)
        // The backend carries these itself, through a SOCKS proxy, or refuses them (#1577).
        if (context.proxy.isSocks && scheme in SOCKS_SCHEMES) return null
        if (scheme in DIRECT_SCHEMES) refuse("an $scheme item cannot go through the proxy")
        var declined: MediaIoResolverProvider? = null
        for (entry in snapshot(localFiles = false)) {
            val resolver = entry.provider.createWith(context)
            if (resolver == null) {
                if (declined == null) declined = entry.provider
                continue
            }
            resolver.resolve(uri, headers)?.let { return it }
        }
        // A local item never reaches a network, so the backend opens it as before.
        if (declined != null && scheme !in LOCAL_SCHEMES) refuse("${declined.id} cannot carry the proxy")
        return null
    }

    /** The first provider that finds [uri] in the download store of [context] answers, over the app's own [reader] (#1529). */
    suspend fun resolveDownload(uri: String, headers: Map<String, String>, context: OpenContext, reader: MediaIoResolver): MediaIo? =
        snapshot(localFiles = false).firstNotNullOfOrNull { it.provider.createForDownloads(context, reader)?.resolve(uri, headers) }

    /**
     * A Kotlin reader of the local file [path], from the first provider that serves local files, for
     * an item that needs one (#430).
     */
    suspend fun resolveLocalFile(path: String): MediaIo? = firstAnswer(localFiles = true, path, emptyMap())

    /** The network status of the first provider, by identifier, that gives one (#461). */
    fun networkStatus(): NetworkStatus? {
        val snapshot = synchronized(lock) { entries.entries.sortedBy { it.key }.map { it.value } }
        return snapshot.firstNotNullOfOrNull { it.provider.networkStatus() }
    }

    private suspend fun firstAnswer(
        localFiles: Boolean,
        uri: String,
        headers: Map<String, String>,
        context: OpenContext = OpenContext(),
    ): MediaIo? {
        for (entry in snapshot(localFiles)) {
            // A provider that keeps segments answers with the player's store (#547).
            val resolver: MediaIoResolver = entry.provider.createWith(context) ?: entry.resolver
            resolver.resolve(uri, headers)?.let { return it }
        }
        return null
    }

    private fun snapshot(localFiles: Boolean): List<Entry> = synchronized(lock) {
        entries.entries.sortedBy { it.key }.map { it.value }.filter { it.provider.servesLocalFiles == localFiles }
    }

    private fun refuse(detail: String): Nothing = throw PlaybackException(PlaybackError.ConfigurationInvalid(detail))
}

/**
 * The schemes whose reader connects to the sender directly. No HTTP proxy carries them, so an item of one
 * fails when a proxy is set (#1005), and no download store answers for them, so it fails on a player
 * that makes no network request (#1215).
 */
internal val DIRECT_SCHEMES: Set<String> =
    setOf("rtmp", "rtmps", "rtsp", "rtsps", "rtp", "udp", "tcp", "srt", "smb", "nfs")

/** Those of [DIRECT_SCHEMES] that a SOCKS proxy can carry, which speak over one TCP connection each. */
private val SOCKS_SCHEMES: Set<String> = setOf("rtmp", "rtsp", "tcp")

/** Every scheme that needs the network: [DIRECT_SCHEMES], and the ones the network module serves. */
internal val NETWORK_SCHEMES: Set<String> = DIRECT_SCHEMES + setOf("http", "https", "ftp")

/**
 * Fails [uri] when its scheme is one of [schemes], for a player that makes no network request
 * (#1215).
 */
internal fun refuseOffline(uri: String, schemes: Set<String>) {
    if (schemeOf(uri) in schemes) throw PlaybackException(PlaybackError.NotDownloaded(uri, uri))
}

/** The schemes of items that never leave the device. A proxy has nothing to carry for them. */
private val LOCAL_SCHEMES: Set<String> = setOf("file", "fd", "pipe", "data")

/**
 * The scheme of [uri] in lower case: the run of letters, digits, `+`, `-` and `.` before the first
 * colon. An address with none, and a one-letter scheme, which is a Windows drive, is a path, whose
 * scheme is `file`. The FFmpeg backend reads schemes by the same rule.
 */
internal fun schemeOf(uri: String): String {
    val end = uri.indexOfFirst { !(it.isLetterOrDigit() && it.code < 128) && it != '+' && it != '-' && it != '.' }
    if (end < 2 || uri[end] != ':') return "file"
    return uri.substring(0, end).lowercase()
}

/** JVM/Android use service metadata. Other targets register through eager module hooks. */
internal expect fun platformMediaIoProviders(): List<MediaIoResolverProvider>
