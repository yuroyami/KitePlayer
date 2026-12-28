@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.NetworkStatus
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.network.dash.Dash
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.LiveItem
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.currentLiveItem
import io.github.yuroyami.kiteplayer.spi.currentWantedBytes
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

/** Public JVM bytecode and a no-argument constructor are required by ServiceLoader. */
internal class KtorMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.network.ktor"

    override fun create(): MediaIoResolver = resolver(store = null, proxy = null)

    // The player's own store, given at each open, so the provider holds none (#547).
    override fun createWith(store: SegmentStore): MediaIoResolver = resolver(store, proxy = null)

    // Each reader's own client sends every request through the player's proxy (#703). A client that
    // cannot send the proxy's login declines, so the item fails rather than connecting without it.
    // The readers wait no longer than the player's stall timeout (#863).
    override fun createWith(context: OpenContext): MediaIoResolver? {
        val proxy = context.proxy
        if (proxy?.username != null && !clientSendsProxyLogin) return null
        return resolver(context.segmentStore, proxy, readerPolicy(context.stallTimeout).copy(retryOpenFor = context.retryOpenFor), context.downloadStore, context.offline, context.itemKeys)
    }

    override fun createForDownloads(context: OpenContext, reader: MediaIoResolver): MediaIoResolver? {
        val store = context.downloadStore ?: return null
        return object : MediaIoResolver {
            override suspend fun resolve(uri: String): MediaIo? = resolve(uri, emptyMap())

            override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
                if (!uri.isHttpUri()) return null
                val downloads = Downloads(store, context.offline, uri)
                if (!downloads.holds(uri)) return null
                val policy = readerPolicy(context.stallTimeout)
                val io = KtorMediaIo.open(uri, readerClient(reader), headers, policy, redirects = null, downloads = downloads, ownsClient = true)
                return playableReader(io, context.itemKeys)
            }
        }
    }

    private fun resolver(
        store: SegmentStore?,
        proxy: NetworkProxy?,
        policy: HttpReaderPolicy = HttpReaderPolicy(),
        downloadStore: SegmentStore? = null,
        offline: Boolean = false,
        itemKeys: ItemKeys? = null,
    ): MediaIoResolver = object : MediaIoResolver {
        override suspend fun resolve(uri: String): MediaIo? = resolve(uri, emptyMap())

        override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
            if (!uri.isHttpUri()) return null
            // What was downloaded answers first, and an offline player asks nothing else (#680).
            val downloads = if (downloadStore != null || offline) Downloads(downloadStore ?: NoDownloads, offline, uri) else null
            // Each session owns its reader and private client, including failed-open cleanup.
            val wanted = currentWantedBytes(uri)
            val live = currentLiveItem()
            val patience = policy.forLive(live)
            val io = whileServerIsBusy(policy, uri) {
                KtorMediaIo.open(uri, null, headers, patience, redirects = null, reuse = store?.let { SegmentReuse(it) }, proxy = proxy, downloads = downloads, wanted = wanted, isLive = live?.isLive)
            }
            // A part of a file is no manifest.
            return if (wanted != null) io else playableReader(io, itemKeys).joined()
        }
    }

    // The platform's, for the player's wait after the network failed an item (#461).
    override fun networkStatus(): NetworkStatus? = platformNetworkStatus()
}

/**
 * The policy of the automatic transport's readers in a player whose stall timeout is [stall]
 * (#863). Each wait is at most 10 seconds and at most [stall]. A read keeps reconnecting for one
 * wait past [stall], so the player's own stall watch ends the session first and reports it as
 * stalled.
 */
internal fun readerPolicy(stall: Duration): HttpReaderPolicy {
    val wait = minOf(10.seconds, stall)
    return HttpReaderPolicy(connectTimeout = wait, readTimeout = wait, reconnectFor = stall + wait)
}

/**
 * This policy for an item that says it is live (#1893). A silence is waited for as long as the player's stall timeout
 * says, and the connection is then made again for as long once more, before the reader gives up.
 */
internal fun HttpReaderPolicy.forLive(item: LiveItem?): HttpReaderPolicy {
    if (item?.isLive != true) return this
    val silence = item.silenceMicros.takeIf { it < Long.MAX_VALUE }?.microseconds ?: 30.seconds
    return copy(readTimeout = silence, reconnectFor = maxOf(reconnectFor.takeIf { it.isFinite() } ?: return copy(readTimeout = silence), silence * 2))
}

/**
 * What the automatic transport hands the player for [io]: the reader of a DASH presentation when
 * [io] answers with a manifest (#400), the reader that serves TTML subtitles as WebVTT when it
 * answers with an HLS master that has them (#439), otherwise [io] itself. A response that says it
 * is HLS is never taken for a manifest. [itemKeys] are the keys of the item, which decide what a
 * protected manifest offers (#1514). [io] is closed when this fails.
 */
internal suspend fun playableReader(io: KtorMediaIo, itemKeys: ItemKeys? = null): MediaIo = try {
    if (HlsTtml.declaredHls(io.contentType, io.location)) {
        HlsTtml.readerIfTtml(io, io::peek) ?: io
    } else {
        Dash.readerIfManifest(io, itemKeys = itemKeys) ?: io
    }
} catch (failure: Throwable) {
    io.close()
    throw failure
}

/** This reader, or for a live stream one that joins its connections without a seam. */
internal fun MediaIo.joined(): MediaIo = if (this is KtorMediaIo && live) LiveTransportStream(this) else this

internal fun String.isHttpUri(): Boolean =
    startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true)
