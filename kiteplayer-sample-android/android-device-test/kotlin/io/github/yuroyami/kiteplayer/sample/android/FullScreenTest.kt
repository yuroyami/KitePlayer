package io.github.yuroyami.kiteplayer.sample.android

import android.app.Instrumentation
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowInsets
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.view.KitePlayerView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The sample's full screen button, ten times while the bundled wide clip plays, and the way back with the back key (#1700). */
@RunWith(AndroidJUnit4::class)
class FullScreenTest {

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun theFilmPlaysOnThroughTenFullScreens() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var view: KitePlayerView
            scenario.onActivity { view = it.findViewById(R.id.player_view) }
            val player = await("the clip opened") { onMain { view.player }?.takeIf { it.state.value.status == PlaybackStatus.Paused } }
            instrumentation.runOnMainSync { player.play() }
            val _ = await("the clip playing") { player.takeIf { it.state.value.status == PlaybackStatus.Playing } }
            val orientation = onMain { view.width > view.height }
            repeat(TIMES) { turn ->
                val before = onMain { view.presentedFrames }
                instrumentation.runOnMainSync { view.onFullScreen!!.invoke() }
                await("landscape in round ${turn + 1}") { onMain { view.isFullScreen && view.width > view.height }.takeIf { it } }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    await("no system bars in round ${turn + 1}") {
                        onMain { !view.rootWindowInsets.isVisible(WindowInsets.Type.statusBars()) }.takeIf { it }
                    }
                }
                await("new frames in round ${turn + 1}") { onMain { view.presentedFrames }.takeIf { it > before + MIN_NEW_FRAMES } }
                if (turn % 2 == 0) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                } else {
                    instrumentation.runOnMainSync { view.onFullScreen!!.invoke() }
                }
                val _ = await("the way back in round ${turn + 1}") { onMain { !view.isFullScreen && (view.width > view.height) == orientation }.takeIf { it } }
            }
            check(player === onMain { view.player }) { "the view has another player" }
            assertEquals(null, player.state.value.error)
        }
    }

    private fun <T> onMain(read: () -> T): T {
        var value: T? = null
        instrumentation.runOnMainSync { value = read() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun <T : Any> await(what: String, read: () -> T?): T {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MILLIS
        while (SystemClock.uptimeMillis() < deadline) {
            read()?.let { return it }
            SystemClock.sleep(POLL_MILLIS)
        }
        throw AssertionError("timed out waiting for $what")
    }

    private companion object {
        const val TIMES = 10
        const val MIN_NEW_FRAMES = 5L
        const val TIMEOUT_MILLIS = 20_000L
        const val POLL_MILLIS = 100L
    }
}
