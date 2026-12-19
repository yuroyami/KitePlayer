package io.github.yuroyami.kiteplayer.sample.android

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.FlashGuard
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.view.KitePlayerView
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration

/**
 * The flash guard on the direct view (#562): a black and white strobe at 5 Hz reaches full white
 * with the guard off, and stays dimmed once its run has started with the guard on. Push the clip
 * from `scripts/testmedia.sh` to `files/testmedia/strobe-5hz.mp4` of the sample app first.
 */
@RunWith(AndroidJUnit4::class)
class FlashGuardViewTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun aStrobeIsDimmedOnTheViewOnlyWithTheGuardOn() {
        val context = instrumentation.targetContext
        val clip = File(context.filesDir, "testmedia/strobe-5hz.mp4")
        check(clip.isFile) { "push the strobe clip to ${clip.absolutePath} first" }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_SOURCE, MainActivity.SOURCE_PATH)
            .putExtra(MainActivity.EXTRA_PATH, clip.absolutePath)
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            lateinit var view: KitePlayerView
            scenario.onActivity { activity ->
                activity.setShowWhenLocked(true)
                activity.setTurnScreenOn(true)
                view = activity.findViewById(R.id.player_view)
            }
            val player = await("the clip opened") { onMain { view.player }?.takeIf { it.state.value.status == PlaybackStatus.Paused } }

            val off = brightestAfterTheRunStarts(player, view, FlashGuard.Off)
            val on = brightestAfterTheRunStarts(player, view, FlashGuard.On)
            Log.i(TAG, "brightest centre level: guard off $off, guard on $on")
            check(off > 0 || on > 0) { "every screenshot was black: is the screen awake and unlocked?" }
            check(off >= 200) { "the strobe never reached white with the guard off: $off" }
            check(on in 41..140) { "the strobe was not dimmed with the guard on: $on (off read $off)" }
        }
    }

    /** Plays the clip from its start under [mode] and returns the brightest centre level seen from 1 s to 3.5 s. */
    private fun brightestAfterTheRunStarts(player: KitePlayer, view: View, mode: FlashGuard): Int {
        runBlocking {
            player.setFlashGuard(mode)
            player.seek(Duration.ZERO)
        }
        instrumentation.runOnMainSync { player.play() }
        val started = SystemClock.uptimeMillis()
        var brightest = 0
        while (SystemClock.uptimeMillis() - started < 3_500) {
            val level = centreLevel(view)
            if (SystemClock.uptimeMillis() - started >= 1_000) brightest = maxOf(brightest, level)
        }
        instrumentation.runOnMainSync { player.pause() }
        return brightest
    }

    /** The brightest channel of the pixel at the centre of [view] in a fresh screenshot. */
    private fun centreLevel(view: View): Int {
        val shot = instrumentation.uiAutomation.takeScreenshot() ?: return 0
        try {
            val origin = IntArray(2)
            var width = 0
            var height = 0
            instrumentation.runOnMainSync {
                view.getLocationOnScreen(origin)
                width = view.width
                height = view.height
            }
            val pixel = shot.getPixel(origin[0] + width / 2, origin[1] + height / 2)
            return maxOf((pixel shr 16) and 0xFF, (pixel shr 8) and 0xFF, pixel and 0xFF)
        } finally {
            shot.recycle()
        }
    }

    private fun <T> onMain(read: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = read() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun <T : Any> await(what: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + 20_000L
        while (SystemClock.uptimeMillis() < deadline) {
            read()?.let { return it }
            SystemClock.sleep(200L)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private companion object {
        const val TAG = "KiteFlashGuardView"
    }
}
