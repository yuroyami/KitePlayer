package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.VideoSize
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.jvm.JvmOverloads

/**
 * Puts the window that shows a player into full screen and back (#1700). It changes the window only: the
 * application gives the player the whole window while [isFullScreen] is true, and the player itself is not
 * touched, so the film plays on.
 *
 * Each platform has its class: `ActivityFullScreen` on Android, `SceneFullScreen` on iOS, `WindowFullScreen` on the
 * desktop JVM and on macOS, and `PageFullScreen` on the web. Wire one to a view this way:
 *
 * ```kotlin
 * val fullScreen = ActivityFullScreen(activity)
 * view.onFullScreen = { fullScreen.toggle(player.state.value.videoSize) }
 * scope.launch { fullScreen.isFullScreen.collect { view.isFullScreen = it } }
 * ```
 *
 * Every member is for the thread of the user interface.
 */
public abstract class KitePlayerFullScreen internal constructor() : AutoCloseable {

    private val on = MutableStateFlow(false)
    private var closed = false

    /** Whether the window is full screen. It follows the viewer too, who can leave with Escape or a back gesture. */
    public val isFullScreen: StateFlow<Boolean> = on.asStateFlow()

    /** False where the system refuses full screen, such as a browser on an iPhone. The button is best left out then. */
    public open val isAvailable: Boolean get() = true

    /**
     * Enters full screen. A phone turns to landscape for a [video] that is wider than it is high and to portrait for
     * one that is higher, and stays as it is held when [video] is null. Nothing happens while it is on already.
     */
    @JvmOverloads
    public fun enter(video: VideoSize? = null) {
        if (closed || on.value || !isAvailable) return
        show(FullScreenTurn.of(video))
    }

    /** Leaves full screen and puts back what [enter] changed. Nothing happens while it is off. */
    public fun leave() {
        if (on.value) restore()
    }

    /** [leave] while it is on, else [enter]. */
    @JvmOverloads
    public fun toggle(video: VideoSize? = null) {
        if (on.value) leave() else enter(video)
    }

    /** Leaves full screen, and refuses every later [enter]. */
    override fun close() {
        if (closed) return
        leave()
        closed = true
        release()
    }

    /** Asks the system for full screen, and calls [changed] once it is there. */
    internal abstract fun show(turn: FullScreenTurn)

    /** Undoes [show], and calls [changed] once it is done. */
    internal abstract fun restore()

    /** Lets go of what the instance listens to. */
    internal open fun release() {}

    internal fun changed(isOn: Boolean) {
        on.value = isOn
    }
}

/** How a phone is turned for a video. */
internal enum class FullScreenTurn {
    Landscape, Portrait, AsHeld;

    companion object {
        fun of(video: VideoSize?): FullScreenTurn = when {
            video == null || video.width == video.height -> AsHeld
            video.width > video.height -> Landscape
            else -> Portrait
        }
    }
}
