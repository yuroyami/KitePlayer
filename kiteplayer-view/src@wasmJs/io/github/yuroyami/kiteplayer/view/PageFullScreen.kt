@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.view

import kotlin.js.JsAny

/**
 * Full screen for a part of a web page (#1700). The browser grants it only inside the viewer's own click or key press, so
 * call [enter] from the handler itself. [isFullScreen] changes once the browser has done it, and follows Escape too.
 *
 * On an Android phone the screen turns for the film. The browser of an iPhone gives full screen to a video element only,
 * which this player does not draw with, so [isAvailable] is false there. Let the player fill the page instead.
 *
 * @param element the element that holds the picture and the controls, or null for the whole page.
 */
public class PageFullScreen(element: JsAny? = null) : KitePlayerFullScreen() {

    private val element: JsAny = element ?: wholePage()
    private val listener = watchFullScreen(this.element) { changed(it) }

    override val isAvailable: Boolean get() = fullScreenAllowed(element)

    override fun show(turn: FullScreenTurn) {
        val orientation = when (turn) {
            FullScreenTurn.Landscape -> "landscape"
            FullScreenTurn.Portrait -> "portrait"
            FullScreenTurn.AsHeld -> ""
        }
        requestFullScreen(element, orientation)
    }

    override fun restore() {
        exitFullScreen(element)
    }

    override fun release() {
        unwatchFullScreen(element, listener)
        changed(false)
    }
}

@JsFun("() => document.documentElement")
private external fun wholePage(): JsAny

@JsFun("""(e) => { const d = e.ownerDocument; return !!((e.requestFullscreen && d.fullscreenEnabled) || (e.webkitRequestFullscreen && d.webkitFullscreenEnabled)); }""")
private external fun fullScreenAllowed(element: JsAny): Boolean

/** Safari before 16.4 has the older name and gives no promise. A phone turns only once the page is full screen. */
@JsFun(
    """(e, orientation) => {
      const turn = () => {
        const screen = e.ownerDocument.defaultView && e.ownerDocument.defaultView.screen;
        if (!orientation || !screen || !screen.orientation || !screen.orientation.lock) return;
        try { const t = screen.orientation.lock(orientation); if (t && t.catch) t.catch(() => {}); } catch (x) {}
      };
      try {
        const asked = e.requestFullscreen ? e.requestFullscreen() : e.webkitRequestFullscreen();
        if (asked && asked.then) asked.then(turn, () => {});
      } catch (x) {}
    }""",
)
private external fun requestFullScreen(element: JsAny, orientation: String)

/** The browser lets go of the orientation by itself. */
@JsFun(
    """(e) => {
      const d = e.ownerDocument;
      if ((d.fullscreenElement || d.webkitFullscreenElement) !== e) return;
      const left = d.exitFullscreen ? d.exitFullscreen() : d.webkitExitFullscreen();
      if (left && left.catch) left.catch(() => {});
    }""",
)
private external fun exitFullScreen(element: JsAny)

@JsFun(
    """(e, changed) => {
      const d = e.ownerDocument;
      const listener = () => changed((d.fullscreenElement || d.webkitFullscreenElement) === e);
      d.addEventListener('fullscreenchange', listener);
      d.addEventListener('webkitfullscreenchange', listener);
      return listener;
    }""",
)
private external fun watchFullScreen(element: JsAny, changed: (Boolean) -> Unit): JsAny

@JsFun(
    """(e, listener) => {
      e.ownerDocument.removeEventListener('fullscreenchange', listener);
      e.ownerDocument.removeEventListener('webkitfullscreenchange', listener);
    }""",
)
private external fun unwatchFullScreen(element: JsAny, listener: JsAny)
