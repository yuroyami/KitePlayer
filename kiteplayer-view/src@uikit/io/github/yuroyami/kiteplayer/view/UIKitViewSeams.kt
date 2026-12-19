@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import platform.UIKit.UIView

/**
 * The default controls over a [KitePlayerUIView]. iOS draws touch controls and tvOS draws controls
 * for the focus engine and the remote, both from [model].
 */
internal interface PlayerControlsOverlay {
    /** The view that holds the controls, laid over the whole player view. */
    val view: UIView

    val model: PlayerControlsModel

    /** The part over the picture, which VoiceOver meets as the video. */
    val picture: UIView

    /** Stops following the model, which the caller closes. */
    fun close()

    /** Draws the model again, for new words that leave what the model shows as it was. */
    fun refresh()
}

/** The controls this platform draws for [model]. */
internal expect fun playerControlsOverlay(model: PlayerControlsModel, scope: CoroutineScope): PlayerControlsOverlay

/** True while [player]'s picture shows on an external display, so this view gives it up. */
internal expect fun showsOnExternalDisplay(player: KitePlayer?): Boolean

/** Calls [listener] when a player starts or stops showing on an external display. */
internal expect fun listenForExternalDisplays(listener: () -> Unit): AutoCloseable
