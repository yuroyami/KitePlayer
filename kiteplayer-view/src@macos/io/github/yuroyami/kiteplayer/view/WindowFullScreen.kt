package io.github.yuroyami.kiteplayer.view

import platform.AppKit.NSWindow
import platform.AppKit.NSWindowDidEnterFullScreenNotification
import platform.AppKit.NSWindowDidExitFullScreenNotification
import platform.AppKit.NSWindowStyleMaskFullScreen
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.darwin.NSObjectProtocol

/**
 * Full screen for the macOS window that [window] gives when it is asked for, in a space of its own as the green button gives it (#1700). [isFullScreen] follows
 * that button and Escape as well, and changes once the window has arrived.
 */
public class WindowFullScreen(private val window: () -> NSWindow?) : KitePlayerFullScreen() {

    /** Full screen for one [window]. */
    public constructor(window: NSWindow) : this({ window })

    /** The window that went into full screen, which is the one to bring back. */
    private var shown: NSWindow? = null

    private val watches: List<NSObjectProtocol> = listOf(
        watch(NSWindowDidEnterFullScreenNotification, true),
        watch(NSWindowDidExitFullScreenNotification, false),
    )

    init {
        if (isThere(window())) changed(true)
    }

    override fun show(turn: FullScreenTurn) {
        val window = window() ?: return
        shown = window
        if (!isThere(window)) window.toggleFullScreen(null)
    }

    override fun restore() {
        val window = shown ?: window() ?: return
        if (isThere(window)) window.toggleFullScreen(null)
    }

    override fun release() {
        for (watch in watches) NSNotificationCenter.defaultCenter.removeObserver(watch)
        changed(false)
    }

    private fun isThere(window: NSWindow?): Boolean = window != null && (window.styleMask and NSWindowStyleMaskFullScreen) != 0uL

    private fun watch(name: String?, on: Boolean): NSObjectProtocol =
        NSNotificationCenter.defaultCenter.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { note ->
            // Every window of the app tells of itself here.
            val moved = note?.`object` as? NSWindow
            if (moved != null && moved == (shown ?: window())) {
                shown = moved.takeIf { on }
                changed(on)
            }
        }
}
