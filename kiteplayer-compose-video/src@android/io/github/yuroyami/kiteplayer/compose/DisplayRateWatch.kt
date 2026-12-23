package io.github.yuroyami.kiteplayer.compose

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.View

/**
 * Tells [tell] the refresh rate of the display that shows a bound view, at the bind and at each
 * change of the display: a phone goes from 120 to 60 Hz with no other sign (#1418). [View] is what
 * [V] is outside a test. Main thread only.
 */
internal class DisplayRateWatch<V : Any>(
    private val rateOf: (V) -> Float,
    /** Calls the given block at each change of a display, until the returned one is called. */
    private val listen: (V, () -> Unit) -> (() -> Unit),
    private val tell: (Float) -> Unit,
) {
    private var binding: Long? = null
    private var stop: (() -> Unit)? = null

    /** Follows the display of [view] for [newBinding] in place of the view before, or only reads it with null. */
    fun follow(view: V, newBinding: Long?) {
        if (newBinding != null) {
            stop?.invoke()
            binding = newBinding
            stop = listen(view) { tell(rateOf(view)) }
        }
        tell(rateOf(view))
    }

    /** Stops if [oldBinding] is the one that is followed. */
    fun leave(oldBinding: Long?) {
        if (oldBinding != null && oldBinding == binding) close()
    }

    fun close() {
        stop?.invoke()
        stop = null
        binding = null
    }
}

internal fun displayRateWatch(tell: (Float) -> Unit): DisplayRateWatch<View> = DisplayRateWatch(
    rateOf = { view -> view.display?.refreshRate ?: 0f },
    listen = { view, changed ->
        val manager = view.context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == view.display?.displayId) changed()
            }
        }
        manager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()));
        { manager?.unregisterDisplayListener(listener) }
    },
    tell = tell,
)
