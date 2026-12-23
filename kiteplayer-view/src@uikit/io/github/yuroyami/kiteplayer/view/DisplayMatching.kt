package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import platform.UIKit.UIWindow

/** Matches the display to what a player plays while a view shows it. Main thread only (#1446). */
internal interface DisplayMatching : AutoCloseable {
    /** The player reports [snapshot], and its view is in [window]. */
    fun follow(window: UIWindow, snapshot: PlayerSnapshot)

    /** Gives the display its own mode back. */
    override fun close()
}

/** The matching for [player], or null where the platform has none. */
internal expect fun displayMatching(player: KitePlayer): DisplayMatching?
