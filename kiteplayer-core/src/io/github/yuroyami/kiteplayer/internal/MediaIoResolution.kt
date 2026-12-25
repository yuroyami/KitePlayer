@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkConfig
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.KeyedMediaIoResolver
import io.github.yuroyami.kiteplayer.spi.MediaIoProviders
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.uri.FileUri

/**
 * One precedence rule for every session open and rebuild, including direct core construction.
 *
 * A file still being written ([MediaItem.growth]) is read through Kotlin (#430), so a local path
 * that automatic resolution leaves to the backend goes to a provider that serves local files. An
 * explicit resolver's answer stands, as it does for every item, and so does turning automatic
 * resolution off. The automatic providers get [context], which carries the proxy rule (#1005).
 */
internal suspend fun resolveMediaIo(
    item: MediaItem,
    config: NetworkConfig,
    context: OpenContext = OpenContext(
        proxy = config.proxy.takeUnless { browserOwnsSockets },
        segmentStore = config.segmentStore,
        downloadStore = config.downloadStore,
        offline = config.offline,
    ),
    localFile: suspend (String) -> MediaIo? = MediaIoProviders::resolveLocalFile,
    automatic: suspend (String, Map<String, String>) -> MediaIo? = { uri, headers ->
        MediaIoProviders.resolve(uri, headers, context)
    },
): MediaIo? {
    val io = when {
        item.io != null -> item.io.open()
        config.ioResolver is KeyedMediaIoResolver -> config.ioResolver.resolve(item.uri, item.headers, context.itemKeys)
        config.ioResolver != null -> config.ioResolver.resolve(item.uri, item.headers)
        config.autoResolve -> automatic(item.uri, item.headers)
            ?: if (item.growth != null) localPathOf(item.uri)?.let { localFile(it) } else null
        else -> null
    }
    // With no reader the backend would connect by itself, which an offline player never does (#1215).
    if (io == null && context.offline) refuseOffline(item.uri, NETWORK_SCHEMES)
    return io
}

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
)

/**
 * True in a browser, where the page has no sockets of its own: the browser makes every connection
 * and applies its own proxy settings, so [io.github.yuroyami.kiteplayer.NetworkConfig.proxy] has
 * nothing to change (#703).
 */
internal val browserOwnsSockets: Boolean get() = playerPlatformName == "js" || playerPlatformName == "wasm"
