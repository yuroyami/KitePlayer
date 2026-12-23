package io.github.yuroyami.kiteplayer.view

import android.annotation.SuppressLint
import android.os.Build
import android.view.View

/**
 * Keeps the system from recolouring this view and everything inside it. Some phones force a dark look
 * on apps with a light theme, and white subtitles and icons then changed colour (#1284).
 */
@SuppressLint("NewApi") // The caller's version decides, so a host test can pass its own.
internal fun View.refuseForceDark(sdkInt: Int = Build.VERSION.SDK_INT) {
    if (sdkInt >= Build.VERSION_CODES.Q) isForceDarkAllowed = false
}
