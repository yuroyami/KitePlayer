package io.github.yuroyami.kiteplayer.sample.android

import android.content.Intent
import android.os.Build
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
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The flash guard on the direct view (#562): a black and white strobe at 5 Hz reaches full white
 * with the guard off, and stays dimmed once its run has started with the guard on. Push the clip
 * from `scripts/testmedia.sh` to `files/testmedia/strobe-5hz.mp4` of the sample app first. Needs a
 * phone, and is skipped on an emulator.
 */
@RunWith(AndroidJUnit4::class)
class FlashGuardViewTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun aStrobeIsDimmedOnTheViewOnlyWithTheGuardOn() {
        // The emulator can hold its MediaCodec decoder for 15 s (#301). Android then ends the whole test process when
        // the player releases that decoder, and every test after this one is lost.
        assumeFalse("the emulator cannot show a strobe through MediaCodec", onEmulator)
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
            // A strobe shown at a few pictures a second is no strobe.
            val fast = minOf(off.picturesPerSecond, on.picturesPerSecond) >= ENOUGH_PICTURES
            check(fast) { "the view showed too few pictures: guard off $off, guard on $on" }
            check(off.brightest > 0 || on.brightest > 0) { "every screenshot was black: is the screen awake and unlocked?" }
            check(off.brightest >= 200) { "the strobe never reached white with the guard off: $off" }
            check(on.brightest in 41..140) { "the strobe was not dimmed with the guard on: $on (off read $off)" }
        }
    }

    /** The brightest centre level seen, and how many pictures the view showed for each second of the clip. */
    private data class Reading(val brightest: Int, val picturesPerSecond: Double)

    /** Plays the clip from its start under [mode] and reads the screen from 1 s to 3.5 s of the clip. */
    private fun brightestAfterTheRunStarts(player: KitePlayer, view: KitePlayerView, mode: FlashGuard): Reading {
        runBlocking {
            player.setFlashGuard(mode)
            player.seek(Duration.ZERO)
        }
        instrumentation.runOnMainSync { player.play() }
        val deadline = SystemClock.uptimeMillis() + 40_000L
        var brightest = 0
        var shownBefore: Long? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val position = player.position()
            if (position >= READ_TO) break
            if (position < READ_FROM) {
                SystemClock.sleep(10L)
                continue
            }
            if (shownBefore == null) shownBefore = onMain { view.presentedFrames }
            brightest = maxOf(brightest, centreLevel(view))
        }
        val shown = shownBefore?.let { onMain { view.presentedFrames } - it } ?: 0L
        instrumentation.runOnMainSync { player.pause() }
        return Reading(brightest, shown * 1_000.0 / (READ_TO - READ_FROM).inWholeMilliseconds)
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
        val READ_FROM = 1.seconds
        val READ_TO = 3_500.milliseconds

        /** The clip has 30 pictures a second, and it is black for three pictures and then white for three. */
        const val ENOUGH_PICTURES = 20.0
        val onEmulator = Build.HARDWARE in setOf("ranchu", "goldfish")
    }
}
