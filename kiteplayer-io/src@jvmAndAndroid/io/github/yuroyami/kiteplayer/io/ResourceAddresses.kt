@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.uri.FileUri

/**
 * The asset name an `android_asset` address names (#457), its `%` escapes decoded, or null for
 * another address. Compose Multiplatform's `Res.getUri` gives such an address on Android.
 */
internal fun assetNameOf(uri: String): String? {
    val prefix = "file:///android_asset/"
    if (!uri.startsWith(prefix)) return null
    return FileUri.percentDecoded(uri.substring(prefix.length).substringBefore('?').substringBefore('#')).takeIf { it.isNotEmpty() }
}
