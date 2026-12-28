package io.github.yuroyami.kiteplayer.view

import java.awt.Component
import java.awt.GraphicsDevice
import java.awt.KeyEventPostProcessor
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities

/**
 * Full screen for an AWT, Swing or Compose window: it covers the screen that it is on, and Escape leaves (#1700).
 * A menu that is open takes the first Escape.
 *
 * [window] is asked each time full screen is entered, so it may answer the window of a component that is not in one yet.
 */
public class WindowFullScreen(private val window: () -> Window?) : KitePlayerFullScreen() {

    /** Full screen for [window]. */
    public constructor(window: Window) : this({ window })

    private var shown: Pair<Window, GraphicsDevice>? = null

    private val escape = KeyEventPostProcessor { event ->
        val ours = shown?.first
        if (ours == null || event.isConsumed || event.id != KeyEvent.KEY_PRESSED || event.keyCode != KeyEvent.VK_ESCAPE) return@KeyEventPostProcessor false
        if (windowOf(event.component) !== ours) return@KeyEventPostProcessor false
        event.consume()
        leave()
        true
    }

    private val closing = object : WindowAdapter() {
        override fun windowClosed(event: WindowEvent) = leave()
    }

    private fun windowOf(component: Component?): Window? = component as? Window ?: SwingUtilities.getWindowAncestor(component)

    override fun show(turn: FullScreenTurn) {
        val window = window() ?: return
        val screen = window.graphicsConfiguration?.device ?: return
        shown = window to screen
        screen.fullScreenWindow = window
        window.addWindowListener(closing)
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventPostProcessor(escape)
        changed(true)
    }

    override fun restore() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventPostProcessor(escape)
        shown?.let { (window, screen) ->
            window.removeWindowListener(closing)
            // Another window may have taken the screen since.
            if (screen.fullScreenWindow === window) screen.fullScreenWindow = null
        }
        shown = null
        changed(false)
    }
}
