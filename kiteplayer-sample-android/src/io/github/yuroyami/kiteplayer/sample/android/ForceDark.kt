package io.github.yuroyami.kiteplayer.sample.android

import android.app.Activity
import android.os.Build

/** The same answer as `android:forceDarkAllowed` in the theme, for this activity's window. */
internal fun Activity.refuseForceDark() {
    if (Build.VERSION.SDK_INT >= 29) window.decorView.isForceDarkAllowed = false
}
