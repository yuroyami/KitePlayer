package io.github.yuroyami.kiteplayer.sample.android

import android.app.Instrumentation
import android.content.pm.ActivityInfo
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.view.KitePlayerView
import org.junit.Test
import org.junit.runner.RunWith

/**
 * KitePlayerView hosts its surface in KiteCanvas's `KiteSurfaceView` (yuroyami/KiteCanvas#34). Ten
 * rotations while the clip plays: after each one, new frames reach the surface at its new size and
 * the picture is on screen. MainActivity handles the rotation itself, so the surface is resized, not
 * made again.
 */
@RunWith(AndroidJUnit4::class)
class ViewRotationTest {

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun tenRotationsWhilePlayingKeepThePicture() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var view: KitePlayerView
            scenario.onActivity { view = it.findViewById(R.id.player_view) }
            val player = await("the clip opened") { onMain { view.player }?.takeIf { it.state.value.status == PlaybackStatus.Paused } }
            instrumentation.runOnMainSync { player.play() }
            await("the clip playing") { player.takeIf { it.state.value.status == PlaybackStatus.Playing } }
            try {
                repeat(ROTATIONS) { turn ->
                    val landscape = turn % 2 == 0
                    val before = onMain { view.presentedFrames }
                    scenario.onActivity {
                        it.requestedOrientation = if (landscape) {
                            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                        }
                    }
                    await("the view turned for rotation ${turn + 1}") {
                        onMain { (view.width > view.height) == landscape && view.width > 0 }.takeIf { it }
                    }
                    await("new frames after rotation ${turn + 1}") {
                        onMain { view.presentedFrames }.takeIf { it > before + MIN_NEW_FRAMES }
                    }
                    val _ = await("the picture after rotation ${turn + 1}") {
                        pictureBrightShare(instrumentation, view).takeIf { it > PICTURE_SHARE }
                    }
                }
                check(player.state.value.error == null) { "the rotations ended in ${player.state.value.error}" }
                // A slow display skips pictures, which the view counts as failed too. They reached the surface.
                instrumentation.runOnMainSync { player.pause() }
                val _ = await("every frame on a surface") {
                    (onMain { view.failedFrames } <= (player.stats.value.lostFrames ?: 0L)).takeIf { it }
                }
            } finally {
                scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
            }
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
        const val ROTATIONS = 10
        const val MIN_NEW_FRAMES = 5L
        const val TIMEOUT_MILLIS = 20_000L
        const val POLL_MILLIS = 200L
    }
}
