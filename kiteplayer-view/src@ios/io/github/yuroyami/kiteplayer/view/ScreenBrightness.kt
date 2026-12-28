@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC
import platform.UIKit.UIScreen

/** The brightness of the screen, which iOS keeps until the device locks, so [restore] gives it back (#1622). */
@KitePlayerInternalApi
@HiddenFromObjC
public class ScreenBrightness : PictureBrightness {
    private var before: Double? = null

    override var level: Float
        get() = UIScreen.mainScreen.brightness.toFloat()
        set(value) {
            if (before == null) before = UIScreen.mainScreen.brightness
            UIScreen.mainScreen.brightness = value.toDouble()
        }

    override fun restore() {
        UIScreen.mainScreen.brightness = before ?: return
        before = null
    }
}
