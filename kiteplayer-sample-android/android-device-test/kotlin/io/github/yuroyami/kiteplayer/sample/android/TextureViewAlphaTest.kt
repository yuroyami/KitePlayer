package io.github.yuroyami.kiteplayer.sample.android

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.mobile.installMobileRenderer
import io.github.yuroyami.kiteplayer.view.KitePlayerView
import io.github.yuroyami.kiteplayer.view.VideoSurfaceKind
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A view made with [VideoSurfaceKind.Texture] fades over what lies behind it (#1445). */
@RunWith(AndroidJUnit4::class)
class TextureViewAlphaTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun halfAlphaMixesThePictureWithTheWhiteBehindIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var activity: Activity
            lateinit var view: KitePlayerView
            scenario.onActivity {
                activity = it
                val first = it.findViewById<KitePlayerView>(R.id.player_view)
                view = KitePlayerView(it, VideoSurfaceKind.Texture).apply { installMobileRenderer() }
                val white = FrameLayout(it).apply {
                    setBackgroundColor(Color.WHITE)
                    addView(view)
                }
                it.addContentView(
                    white,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
                val player = first.player
                first.player = null
                view.player = player
            }
            // The clip is paused, so the picture stays the same between the two reads.
            val whole = awaitPicture(activity, view)
            instrumentation.runOnMainSync { view.alpha = 0.5f }
            SystemClock.sleep(SETTLE_MILLIS)
            val faded = middleOf(activity, view)
            for (channel in 0..2) {
                val expected = (whole[channel] + 255) / 2
                assertEquals("channel $channel of the mixed colour", expected.toDouble(), faded[channel].toDouble(), 4.0)
            }
        }
    }

    /** Waits until the middle of the view shows neither the white behind it nor the black letterbox. */
    private fun awaitPicture(activity: Activity, view: KitePlayerView): IntArray {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        var last = intArrayOf(0, 0, 0)
        while (SystemClock.uptimeMillis() < deadline) {
            last = middleOf(activity, view)
            if (last.max() > 40 && last.min() < 200) return last
            SystemClock.sleep(200)
        }
        throw AssertionError("no picture in the window: the middle stayed at ${last.toList()}")
    }

    private fun middleOf(activity: Activity, view: KitePlayerView): IntArray {
        val at = IntArray(2)
        lateinit var copy: Bitmap
        instrumentation.runOnMainSync {
            view.getLocationInWindow(at)
            at[0] += view.width / 2
            at[1] += view.height / 2
            val decor = activity.window.decorView
            copy = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        }
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(activity.window, copy, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
        check(done.await(5, TimeUnit.SECONDS)) { "PixelCopy gave no answer" }
        assertEquals("PixelCopy", PixelCopy.SUCCESS, result)
        val pixel = copy.getPixel(at[0], at[1])
        copy.recycle()
        return intArrayOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
    }

    private companion object {
        const val TIMEOUT_MILLIS = 40_000L
        const val SETTLE_MILLIS = 500L
    }
}
