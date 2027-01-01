package io.github.yuroyami.kiteplayer.view

import android.graphics.BitmapFactory
import android.graphics.Bitmap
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

/** The cover in [bytes], at a whole part of its size when it has more pixels than any screen. Android cannot draw a bitmap over 100 MB. */
internal fun decodePoster(bytes: ByteArray): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return null
    var sample = 1
    while (options.outWidth.toLong() / sample * (options.outHeight / sample) > MAX_POSTER_PIXELS) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

private const val MAX_POSTER_PIXELS = 4096L * 4096
