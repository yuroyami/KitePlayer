package io.github.yuroyami.kiteplayer.view

import platform.AppKit.NSWindow
import platform.AppKit.NSWindowDidEnterFullScreenNotification
import platform.AppKit.NSWindowDidExitFullScreenNotification
import platform.AppKit.NSWindowStyleMaskFullScreen
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.darwin.NSObjectProtocol

/**
 * Full screen for a macOS [window], in a space of its own as the green button gives it (#1700). [isFullScreen] follows
 * that button and Escape as well, and changes once the window has arrived.
 */
public class WindowFullScreen(private val window: NSWindow) : KitePlayerFullScreen() {

    private val watches: List<NSObjectProtocol> = listOf(
        watch(NSWindowDidEnterFullScreenNotification, true),
        watch(NSWindowDidExitFullScreenNotification, false),
    )

    init {
        changed(isThere())
    }

    override fun show(turn: FullScreenTurn) {
        if (!isThere()) window.toggleFullScreen(null)
    }

    override fun restore() {
        if (isThere()) window.toggleFullScreen(null)
    }

    override fun release() {
        for (watch in watches) NSNotificationCenter.defaultCenter.removeObserver(watch)
        changed(false)
    }

    private fun isThere(): Boolean = (window.styleMask and NSWindowStyleMaskFullScreen) != 0uL

    private fun watch(name: String?, on: Boolean): NSObjectProtocol =
        NSNotificationCenter.defaultCenter.addObserverForName(name, `object` = window, queue = NSOperationQueue.mainQueue) { _ -> changed(on) }
}
