package io.github.yuroyami.kiteplayer.view

import platform.QuartzCore.CAMetalLayer
import kotlin.concurrent.Volatile

/** Creates the renderer that a [KitePlayerNSView] shows its player through, over the view's own layer. */
public fun interface MacPlayerViewRendererFactory {
    public fun create(metalLayer: CAMetalLayer): PlayerViewRenderer
}

/**
 * What a [KitePlayerNSView] uses when it has no [KitePlayerNSView.rendererFactory] of its own.
 *
 * The `kiteplayer` module's `KitePlayer(config)` sets [rendererFactory] when it builds a player on
 * the FFmpeg backend, so `view.player = player` alone shows the picture. `KitePlayer.create` sets
 * nothing. A factory set on the view itself always wins.
 */
public object PlayerViewDefaults {
    /** The factory that a view with none of its own uses, or null for no default. */
    @Volatile
    public var rendererFactory: MacPlayerViewRendererFactory? = null
}
