@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVKit.AVRoutePickerView
import platform.CoreGraphics.CGRectZero
import kotlinx.cinterop.readValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import platform.UIKit.UIColor
import platform.UIKit.UIViewAutoresizingFlexibleHeight
import platform.UIKit.UIViewAutoresizingFlexibleWidth
import platform.UIKit.UIView
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene

/**
 * Shows a player's video full screen on a connected display, such as a TV on a cable or an AirPlay
 * receiver, while the phone keeps its controls (#698).
 *
 * iOS hands a scene with the external display role only to the app's own scene delegate, so the
 * app opts in. It declares that role in its scene configuration, calls [attach] when such a scene
 * connects, and closes the handle when the scene disconnects.
 *
 * ```kotlin
 * // In the scene delegate of the external display role:
 * handle = KitePlayerExternalDisplay.attach(player, windowScene)
 * // When that scene disconnects:
 * handle?.close()
 * ```
 *
 * While attached, every [KitePlayerUIView] of that player on the phone shows black, so the app can
 * lay its controls over it, and the picture draws on the external screen at that screen's size,
 * scale and HDR headroom. Playback does not pause at either change. All calls belong to the main
 * thread. The picture on the external screen is not proven on a wired display or a TV.
 */
public object KitePlayerExternalDisplay {
    /**
     * Moves [player]'s video to [scene], a scene with the external display role. Attaching a second
     * scene for the same player first returns the video from the one before. Close the handle to
     * bring the video back to the phone. [KitePlayerUIView] and `KitePlayerVideo` take it back by
     * themselves; an app that attached a renderer of its own attaches it again when [players] no longer
     * names the player.
     *
     * An app that made its player with a renderer factory of its own gives it as [rendererFactory], as
     * it does to [KitePlayerUIView.rendererFactory]. Null takes the default one.
     */
    public fun attach(
        player: KitePlayer,
        scene: UIWindowScene,
        rendererFactory: ApplePlayerViewRendererFactory? = null,
    ): AutoCloseable {
        ExternalDisplays.handles[player]?.close()
        val screenView = KitePlayerUIView().apply {
            external = true
            if (rendererFactory != null) this.rendererFactory = rendererFactory
        }
        val controller = UIViewController()
        screenView.setFrame(controller.view.bounds)
        screenView.autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
        controller.view.addSubview(screenView)
        val window = UIWindow(windowScene = scene).apply {
            backgroundColor = UIColor.blackColor
            rootViewController = controller
        }
        // The phone's views let go of the renderer first, so the player has one picture at a time.
        val handle = ExternalHandle(player, screenView, window)
        ExternalDisplays.handles[player] = handle
        ExternalDisplays.notifyChanged()
        screenView.player = player
        window.hidden = false
        return handle
    }

    /** The players whose video shows on an external display now (#1435). */
    public val players: StateFlow<Set<KitePlayer>> get() = ExternalDisplays.players

    /** True while [player]'s video shows on an external display. */
    public fun isAttached(player: KitePlayer): Boolean = ExternalDisplays.handles.containsKey(player)

    private class ExternalHandle(
        private val player: KitePlayer,
        private val view: KitePlayerUIView,
        private val window: UIWindow,
    ) : AutoCloseable {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            view.player = null
            window.hidden = true
            window.rootViewController = null
            if (ExternalDisplays.handles[player] === this) {
                ExternalDisplays.handles.remove(player)
                ExternalDisplays.notifyChanged()
            }
        }
    }
}

/** Which players show on an external display, and the phone views that follow it. Main thread only. */
internal object ExternalDisplays {
    val handles = mutableMapOf<KitePlayer, AutoCloseable>()
    private val listeners = mutableSetOf<() -> Unit>()
    val players = MutableStateFlow<Set<KitePlayer>>(emptySet())

    fun isAway(player: KitePlayer?): Boolean = player != null && handles.containsKey(player)

    fun listen(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun notifyChanged() {
        players.value = handles.keys.toSet()
        listeners.toList().forEach { it() }
    }
}

/**
 * The system's route picker, which lets a user pick an AirPlay receiver for the picture and the
 * sound (#698). Add it to a view hierarchy like any [UIView]; a Compose app hosts it in a
 * `UIKitView`. Video receivers come first in its list.
 */
public class KiteRoutePicker : UIView(frame = CGRectZero.readValue()) {
    private val picker = AVRoutePickerView(frame = CGRectZero.readValue()).apply {
        prioritizesVideoDevices = true
        autoresizingMask = UIViewAutoresizingFlexibleWidth or UIViewAutoresizingFlexibleHeight
    }

    /** The colour of the picker's icon. */
    public var tint: UIColor
        get() = picker.tintColor
        set(value) {
            picker.tintColor = value
        }

    /** The colour of the icon while a route is active. */
    public var activeTint: UIColor
        get() = picker.activeTintColor ?: picker.tintColor
        set(value) {
            picker.activeTintColor = value
        }

    init {
        picker.setFrame(bounds)
        addSubview(picker)
    }
}

internal actual fun showsOnExternalDisplay(player: KitePlayer?): Boolean = ExternalDisplays.isAway(player)

internal actual fun listenForExternalDisplays(listener: () -> Unit): AutoCloseable = ExternalDisplays.listen(listener)
