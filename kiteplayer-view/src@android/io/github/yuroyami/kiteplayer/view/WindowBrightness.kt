@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi

/** The brightness of the window of [context], which needs no permission and changes nothing outside it (#1622). */
@KitePlayerInternalApi
public class WindowBrightness(private val context: Context) : PictureBrightness {
    private var before: Float? = null

    private val window: Window? get() {
        var at: Context? = context
        while (at is ContextWrapper) {
            if (at is Activity) return at.window
            at = at.baseContext
        }
        return null
    }

    /** The window's own, or the one of the system, which stands from 0 to 255. */
    override var level: Float
        get() {
            val own = window?.attributes?.screenBrightness ?: return 1f
            if (own >= 0f) return own
            return Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        }
        set(value) {
            val window = window ?: return
            if (before == null) before = window.attributes.screenBrightness
            // At zero some screens go dark, and nobody finds the way back.
            set(window, value.coerceIn(0.01f, 1f))
        }

    override fun restore() {
        val old = before ?: return
        before = null
        window?.let { set(it, old) }
    }

    private fun set(window: Window, value: Float) {
        window.attributes = WindowManager.LayoutParams().apply {
            copyFrom(window.attributes)
            screenBrightness = value
        }
    }
}
