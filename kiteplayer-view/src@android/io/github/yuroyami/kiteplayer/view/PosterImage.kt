package io.github.yuroyami.kiteplayer.view

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import io.github.yuroyami.kiteplayer.VideoScale

/** The poster of a [KitePlayerView], between the subtitles and the controls. A screen reader and every touch pass it by. */
internal class PosterImage(context: Context) : ImageView(context) {
    /** How long the next fade takes, in milliseconds. */
    var fadeMillis: Long = 0

    init {
        setBackgroundColor(Color.BLACK)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }

    fun draw(look: PosterLook<Drawable>) {
        scaleType = when (look.scale) {
            VideoScale.Fill -> ScaleType.CENTER_CROP
            VideoScale.Stretch -> ScaleType.FIT_XY
            else -> ScaleType.FIT_CENTER
        }
        if (look.shown) {
            animate().cancel()
            setImageDrawable(look.picture)
            alpha = 1f
            visibility = View.VISIBLE
        } else if (visibility == View.VISIBLE) {
            // The picture stays for the fade, also when the look has none any more.
            animate().alpha(0f).setDuration(fadeMillis).withEndAction { visibility = View.GONE }
        }
    }
}
