package io.github.yuroyami.kiteplayer.compose

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.yuroyami.kiteplayer.view.ActivityFullScreen
import io.github.yuroyami.kiteplayer.view.KitePlayerFullScreen

@Composable
internal actual fun platformFullScreen(): KitePlayerFullScreen? {
    val context = LocalContext.current
    return remember(context) { activityOf(context)?.let(::ActivityFullScreen) }
}

private tailrec fun activityOf(context: Context?): Activity? = when (context) {
    is Activity -> context
    is ContextWrapper -> activityOf(context.baseContext)
    else -> null
}
