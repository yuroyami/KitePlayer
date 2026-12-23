package io.github.yuroyami.kiteplayer.swift

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.mobile.kiteFFmpegPictureResolver
import io.github.yuroyami.kiteplayer.output.SampleBufferVideoRenderer
import io.github.yuroyami.kiteplayer.view.KitePlayerPictureInPicture
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.AVFoundation.AVSampleBufferDisplayLayer

/** Shows a player's picture in a layer until [close], for the views of the Swift package (#393). */
public class KiteLayerVideo internal constructor(
    private val player: KitePlayer,
    private val renderer: SampleBufferVideoRenderer,
) : AutoCloseable {
    private val closed = atomic(false)

    /**
     * Takes the picture off the layer and frees what drew it (#1394). It returns at once, a second call
     * does nothing, and it never throws: a player that closed first is the ordinary order when a
     * screen goes away, and a throw here ended the app (#1393).
     */
    @OptIn(KitePlayerInternalApi::class)
    override fun close() {
        if (!closed.compareAndSet(expect = false, update = true)) return
        try {
            player.detachRenderer(renderer)
        } catch (_: IllegalStateException) {
            // The player is closed, and it detached everything.
        }
        // The next renderer of this layer may start now, and the wait for this one's worker is not
        // the main thread's.
        renderer.leaveLayer()
        closing.launch { renderer.close() }
    }

    private companion object {
        val closing = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}

/**
 * Attaches a renderer that draws [player]'s picture into [layer]. A VideoToolbox frame reaches the
 * layer with no copy, and a software frame with one copy for each plane. A closed player shows nothing.
 */
public fun KiteSwift.attachLayer(player: KitePlayer, layer: AVSampleBufferDisplayLayer): KiteLayerVideo {
    val renderer = SampleBufferVideoRenderer(layer, kiteFFmpegPictureResolver())
    val shown = KiteLayerVideo(player, renderer)
    try {
        player.attachRenderer(renderer)
    } catch (_: IllegalStateException) {
        shown.close()
    }
    return shown
}

/**
 * The small floating window over [layer], which one of the package's views draws [player] into, or null
 * on a device that has none. Main thread only.
 */
public fun KiteSwift.pictureInPicture(player: KitePlayer, layer: AVSampleBufferDisplayLayer): KitePlayerPictureInPicture? =
    KitePlayerPictureInPicture.createOrNull(player, layer)
