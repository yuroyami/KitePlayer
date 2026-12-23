package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer

/** iOS has no display whose mode an app can ask for. */
internal actual fun displayMatching(player: KitePlayer): DisplayMatching? = null
