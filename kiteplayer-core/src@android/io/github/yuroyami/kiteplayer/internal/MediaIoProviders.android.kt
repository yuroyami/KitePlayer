@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import java.util.ServiceLoader

/** The reader providers the services files name, without one that cannot load (see [loadableProviders]). */
internal actual fun platformMediaIoProviders(): List<MediaIoResolverProvider> =
    loadableProviders(ServiceLoader.load(MediaIoResolverProvider::class.java, MediaIoResolverProvider::class.java.classLoader).iterator()) { failure ->
        android.util.Log.w("KitePlayer", "a reader provider could not be loaded and is left out", failure)
    }
