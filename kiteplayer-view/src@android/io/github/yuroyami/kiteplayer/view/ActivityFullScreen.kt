package io.github.yuroyami.kiteplayer.view

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Full screen for the window of [activity]: no system bars, the picture on both sides of the camera hole, the phone
 * turned for the film, and the back gesture leaves (#1700).
 *
 * The phone turns only when the activity keeps itself through a rotation, which takes this line in the manifest.
 * Without it Android would build the activity again in the middle of the film:
 *
 * ```xml
 * android:configChanges="orientation|screenSize|smallestScreenSize|screenLayout"
 * ```
 *
 * Call [close] in `onDestroy`.
 */
public class ActivityFullScreen(private val activity: Activity) : KitePlayerFullScreen() {

    private var before: Before? = null
    private var back: AutoCloseable? = null

    override fun show(turn: FullScreenTurn) {
        val window = activity.window
        before = Before(
            orientation = activity.requestedOrientation,
            cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) window.attributes.layoutInDisplayCutoutMode else 0,
        )
        hideBars(window)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            setCutout(window, WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES)
        }
        if (turn != FullScreenTurn.AsHeld && keepsItselfThroughARotation()) {
            activity.requestedOrientation = when (turn) {
                FullScreenTurn.Landscape -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            }
        }
        back = watchBack()
        changed(true)
    }

    override fun restore() {
        back?.close()
        back = null
        val old = before
        before = null
        val window = activity.window
        showBars(window)
        if (old != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setCutout(window, old.cutout)
            if (activity.requestedOrientation != old.orientation) activity.requestedOrientation = old.orientation
        }
        changed(false)
    }

    private fun setCutout(window: Window, mode: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || window.attributes.layoutInDisplayCutoutMode == mode) return
        window.attributes = WindowManager.LayoutParams().apply {
            copyFrom(window.attributes)
            layoutInDisplayCutoutMode = mode
        }
    }

    private var oldBehavior = 0
    private var oldFlags = 0

    private fun hideBars(window: Window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = window.decorView.windowInsetsController ?: return
            oldBehavior = bars.systemBarsBehavior
            bars.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            with(window.decorView) {
                oldFlags = systemUiVisibility
                systemUiVisibility = oldFlags or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }
        }
    }

    private fun showBars(window: Window) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = window.decorView.windowInsetsController ?: return
            bars.show(WindowInsets.Type.systemBars())
            bars.systemBarsBehavior = oldBehavior
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = oldFlags
        }
    }

    private fun keepsItselfThroughARotation(): Boolean {
        val needed = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE
        val kept = try {
            activity.packageManager.getActivityInfo(activity.componentName, 0).configChanges
        } catch (_: PackageManager.NameNotFoundException) {
            0
        }
        return kept and needed == needed
    }

    /**
     * An application that opted into the new back gesture gets it from the dispatcher and never as a key, and any other
     * one gets the key and never the callback. So both are watched, and one of them comes.
     */
    private fun watchBack(): AutoCloseable {
        val key = BackKey(activity.window, ::leave)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return key
        val dispatcher = activity.onBackInvokedDispatcher
        val gesture = OnBackInvokedCallback { leave() }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, gesture)
        return AutoCloseable {
            dispatcher.unregisterOnBackInvokedCallback(gesture)
            key.close()
        }
    }

    private class Before(val orientation: Int, val cutout: Int)
}

/**
 * Takes the back key of [window] after the views had it, so a menu that is open closes first. It stands in front of the
 * window's own callback, and steps out of the way when somebody else stands in front of it by then.
 */
private class BackKey(private val window: Window, private val leave: () -> Unit) : AutoCloseable {
    private val own: Window.Callback? = window.callback
    private var active = own != null
    private val inFront = own?.let {
        object : Window.Callback by it {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (!active || event.keyCode != KeyEvent.KEYCODE_BACK) return it.dispatchKeyEvent(event)
                if (window.superDispatchKeyEvent(event)) return true
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) leave()
                return true
            }

            // Kotlin's `by` leaves out the methods that have a body in the Java interface.
            override fun onProvideKeyboardShortcuts(data: List<KeyboardShortcutGroup>?, menu: Menu?, deviceId: Int) =
                it.onProvideKeyboardShortcuts(data, menu, deviceId)

            override fun onPointerCaptureChanged(hasCapture: Boolean) = it.onPointerCaptureChanged(hasCapture)
        }
    }

    init {
        if (inFront != null) window.callback = inFront
    }

    override fun close() {
        active = false
        if (inFront != null && window.callback === inFront) window.callback = own
    }
}
