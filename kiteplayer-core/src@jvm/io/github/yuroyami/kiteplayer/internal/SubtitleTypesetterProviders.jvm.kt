@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.spi.SubtitleTypesetterProvider
import java.util.ServiceLoader

/** The subtitle typesetters the services files name, without one that cannot load (see [loadableProviders]). */
internal actual fun platformSubtitleTypesetterProviders(): List<SubtitleTypesetterProvider> =
    loadableProviders(ServiceLoader.load(SubtitleTypesetterProvider::class.java, SubtitleTypesetterProvider::class.java.classLoader).iterator()) { failure ->
        KiteLog.log("KitePlayer", "a subtitle typesetter could not be loaded and is left out: ${failure.message}")
    }
