package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.mobile.installDesktopRenderer
import io.github.yuroyami.kiteplayer.view.KitePlayerAwtView
import io.github.yuroyami.kiteplayer.view.WindowFullScreen
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JFrame
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A film in a desktop window that enters and leaves full screen ten times while it plays (#1700). Needs a display. */
class FullScreenPlaybackTest {

    @Test
    fun theFilmPlaysOnThroughTenFullScreens() = runBlocking {
        if (GraphicsEnvironment.isHeadless() || GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.isEmpty()) {
            println("FullScreenPlaybackTest skipped: no display")
            return@runBlocking
        }
        val film = requireTestMedia(
            File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia", "sync1080p30.mp4").takeIf { it.isFile },
            "no sync1080p30.mp4 to play; run scripts/testmedia.sh",
        )
        val sound = CapturingOutput()
        lateinit var frame: JFrame
        lateinit var view: KitePlayerAwtView
        lateinit var fullScreen: WindowFullScreen
        SwingUtilities.invokeAndWait {
            view = KitePlayerAwtView().apply { installDesktopRenderer(); preferredSize = Dimension(480, 270) }
            frame = JFrame("full screen").apply { add(view); pack(); setLocation(40, 40); isVisible = true }
            fullScreen = WindowFullScreen(frame)
        }
        try {
            KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), sound))).use { player ->
                val events = CopyOnWriteArrayList<PlayerEvent>()
                val listening = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { player.events.collect { events += it } }
                SwingUtilities.invokeAndWait { view.player = player }
                player.open(MediaItem(film.path))
                player.play()
                withTimeout(10.seconds) { while (player.position() < 200.milliseconds) delay(10) }
                val opened = events.size
                val screen = frame.graphicsConfiguration.bounds
                val small = onUi { frame.bounds }
                var drawn = onUi { view.presentedFrames }
                repeat(10) { round ->
                    onUi { fullScreen.enter(player.state.value.videoSize) }
                    assertTrue(fullScreen.isFullScreen.value)
                    until("the window covers the screen in round $round") { frame.bounds == screen && view.width == screen.width }
                    delay(150)
                    if (round % 2 == 0) onUi { fullScreen.leave() } else onUi { press(view, KeyEvent.VK_ESCAPE) }
                    assertFalse(fullScreen.isFullScreen.value, "round $round")
                    until("the window is small again in round $round") { near(frame.bounds, small) }
                    delay(150)
                    val now = onUi { view.presentedFrames }
                    assertTrue(now > drawn, "no new picture in round $round")
                    drawn = now
                }
                assertEquals(PlaybackStatus.Playing, player.state.value.status)
                assertEquals(0, player.stats.value.audioUnderruns)
                assertEquals(emptyList(), events.drop(opened).filter { it is PlayerEvent.SeekCompleted || it is PlayerEvent.Opened || it is PlayerEvent.Failed })
                listening.cancel()
            }
        } finally {
            onUi {
                fullScreen.close()
                view.release()
                frame.dispose()
            }
            sound.close()
        }
    }

    /** A window without a window manager can come back a few pixels off. */
    private fun near(a: Rectangle, b: Rectangle): Boolean = kotlin.math.abs(a.width - b.width) < 60 && kotlin.math.abs(a.height - b.height) < 60

    private fun press(on: KitePlayerAwtView, key: Int) {
        val event = KeyEvent(on, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, key, KeyEvent.CHAR_UNDEFINED)
        KeyboardFocusManager.getCurrentKeyboardFocusManager().dispatchEvent(event)
    }

    private suspend fun <T> onUi(work: () -> T): T = withContext(Dispatchers.IO) {
        var answer: Result<T>? = null
        SwingUtilities.invokeAndWait { answer = runCatching(work) }
        answer!!.getOrThrow()
    }

    private suspend fun until(what: String, check: () -> Boolean) {
        val met = kotlinx.coroutines.withTimeoutOrNull(5.seconds) { while (!onUi(check)) delay(10); true }
        assertTrue(met == true, what)
    }
}
