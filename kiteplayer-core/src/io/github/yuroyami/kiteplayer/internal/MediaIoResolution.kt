@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.MediaIoProviders
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.LiveItem
import io.github.yuroyami.kiteplayer.spi.withItemKeys
import io.github.yuroyami.kiteplayer.spi.withLiveItem
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.withContext

/**
 * One precedence rule for every session open and rebuild, including direct core construction.
 *
 * A file still being written ([MediaItem.growth]) is read through Kotlin (#430), so a local path
 * that automatic resolution leaves to the backend goes to a provider that serves local files. So does
 * an HLS or DASH stream in a folder (#1901), because its qualities, its languages and its keys are read in
 * Kotlin, over a reader that opens the files it names. An
 * explicit resolver's answer stands, as it does for every item, and so does turning automatic
 * resolution off. The automatic providers get [context], which carries the proxy rule (#1005).
 * A resolver runs with [around] in its context, such as what its requests tell the delivery network (#1578). An item's own
 * reader does not, because one that comes after a cancel would be lost there and never closed.
 */
internal suspend fun resolveMediaIo(
    item: MediaItem,
    config: NetworkConfig,
    context: OpenContext = OpenContext(
        proxy = config.proxy.takeUnless { browserOwnsSockets },
        segmentStore = config.segmentStore,
        downloadStore = config.downloadStore,
        offline = config.offline,
        retryOpenFor = config.retryOpenFor,
    ),
    around: CoroutineContext = EmptyCoroutineContext,
    localFile: suspend (String) -> MediaIo? = MediaIoProviders::resolveLocalFile,
    downloaded: suspend (String, Map<String, String>, MediaIoResolver) -> MediaIo? = { uri, headers, reader ->
        MediaIoProviders.resolveDownload(uri, headers, context, reader)
    },
    automatic: suspend (String, Map<String, String>) -> MediaIo? = { uri, headers ->
        MediaIoProviders.resolve(uri, headers, context)
    },
): MediaIo? {
    // The file of an item of several that this open plays (#1686).
    if (item.parts.isNotEmpty()) {
        val part = item.playedPart()
        return namingPart(part.uri) { resolveMediaIo(part, config, context, around, localFile, downloaded, automatic) }
    }
    val live = LiveItem(item.isLive, context.stallTimeout.inWholeMicroseconds)
    val io = when {
        item.io != null -> item.io.open()
        // What was downloaded answers first, and the app's reader brings only what is not stored (#1529).
        config.ioResolver != null -> (if (context.downloadStore == null) null else downloaded(item.uri, item.headers, config.ioResolver))
            ?: withItemKeys(context.itemKeys) { withContext(around) { withLiveItem(live) { config.ioResolver.resolve(item.uri, item.headers) } } }
        config.autoResolve -> withContext(around) { withLiveItem(live) { automatic(item.uri, item.headers) } }
            ?: localPathOf(item.uri)?.takeIf { item.growth != null || namesAStream(item, it) }?.let { localFile(it) }
        else -> null
    }
    // With no reader the backend would connect by itself, which an offline player never does (#1215).
    if (io == null && context.offline) refuseOffline(item.uri, NETWORK_SCHEMES)
    return io
}

/**
 * Whether the file at [path] is the playlist or manifest of a stream, by the hint of [item] or else by its name.
 * An item that says which protocols the playlist may use goes to FFmpeg, which knows them.
 */
private fun namesAStream(item: MediaItem, path: String): Boolean {
    if ("protocol_whitelist" in item.openOptions) return false
    item.formatHint?.let { return it.lowercase() in STREAM_HINTS }
    val name = path.lowercase()
    return name.endsWith(".m3u8") || name.endsWith(".mpd") || name.replace('\\', '/').let { it.endsWith(".ism/manifest") || it.endsWith(".isml/manifest") }
}

private val STREAM_HINTS = setOf("hls", "applehttp", "dash")

/**
 * The local file [uri] names, a bare path or a `file:` address with its escapes decoded, or null for
 * any other scheme (#655). See [FileUri.localPath].
 */
internal fun localPathOf(uri: String): String? = FileUri.localPath(uri)

/**
 * The settings every open of a player with this config passes to its backend and providers (#1005).
 * In a browser, which owns every connection, the proxy is left out (#703). [itemKeys] are the keys
 * of the item that opens.
 */
internal fun PlayerConfig.openContext(browser: Boolean = browserOwnsSockets, itemKeys: ItemKeys? = null): OpenContext = OpenContext(
    stallTimeout = buffer.stallTimeout,
    proxy = network.proxy.takeUnless { browser },
    segmentStore = network.segmentStore,
    downloadStore = network.downloadStore,
    offline = network.offline,
    decoderTuning = decoderTuning,
    itemKeys = itemKeys,
    retryOpenFor = network.retryOpenFor,
)

/**
 * True in a browser, where the page has no sockets of its own: the browser makes every connection
 * and applies its own proxy settings, so [io.github.yuroyami.kiteplayer.NetworkConfig.proxy] has
 * nothing to change (#703).
 */
internal val browserOwnsSockets: Boolean get() = playerPlatformName == "js" || playerPlatformName == "wasm"
