@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.CoverArt
import io.github.yuroyami.kiteplayer.KitePlayerWorker
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.WorkerMessage
import io.github.yuroyami.kiteplayer.encode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The browser's media session for a player in a Web Worker, which only the page can hold (#1337). */
class WorkerMediaSessionTest {

    private fun playing(position: Duration, snapshot: PlayerSnapshot, player: KitePlayerWorker) {
        player.receive(WorkerMessage.State(snapshot).encode())
        player.receive(WorkerMessage.Progressed(Progress(position = position)).encode())
    }

    private val items = listOf(MediaItem("https://a.test/1.mp3", title = "One"), MediaItem("https://a.test/2.mp3", title = "Two"))

    private fun snapshot(status: PlaybackStatus = PlaybackStatus.Paused) = PlayerSnapshot(
        status = status,
        media = items[1],
        duration = 100.seconds,
        seekable = true,
        queue = items,
        queueIndex = 1,
        queueOrder = listOf(0, 1),
    )

    @Test
    fun theSessionShowsTheItemAndItsButtonsReachTheWorker() = runTest {
        val sent = mutableListOf<String>()
        // Each button also says that somebody is there (#1790).
        val worker = listeningWorker { if (it != "reportViewerAct") sent += it }
        val player = KitePlayerWorker.onWorkerForTest(worker)
        val session = fakeBrowserSession()
        val media = KitePlayerMediaSession(player, session, 15.seconds)
        playing(2.seconds, snapshot(), player)
        player.receive(WorkerMessage.Cover(CoverArt(byteArrayOf(1, 2, 3), "image/png")).encode())
        eventually("no title: ${titleOf(session)}") { titleOf(session) == "Two" }
        eventually("no cover") { coverOf(session).startsWith("blob:") }

        press(session, "play")
        press(session, "pause")
        press(session, "previoustrack")
        eventually("sent $sent") { sent.size == 3 }
        assertEquals(listOf("play", "pause", "previous"), sent.toList())

        // Past the first three seconds the button starts the item again.
        playing(10.seconds, snapshot(), player)
        press(session, "previoustrack")
        press(session, "seekforward")
        press(session, "seekforward")
        eventually("sent $sent") { sent.size == 6 }
        assertTrue("seek 0" in sent, "$sent")
        assertEquals(listOf("requestSeek 25000000", "requestSeek 40000000"), sent.filter { it.startsWith("requestSeek") })
        media.close()
        player.close()
    }

    @Test
    fun thePositionCountsOnBetweenTheReports() = runTest {
        val player = KitePlayerWorker.onWorkerForTest(listeningWorker { })
        playing(10.seconds, snapshot(PlaybackStatus.Playing), player)
        withContext(Dispatchers.Default) { delay(80.milliseconds) }
        assertTrue(player.position() > 10.seconds + 50.milliseconds, "${player.position()}")
        playing(10.seconds, snapshot(), player)
        assertEquals(10.seconds, player.position())
        playing(100.seconds, snapshot(PlaybackStatus.Playing), player)
        assertEquals(100.seconds, player.position(), "never past the end")
        player.close()
    }

    private suspend fun eventually(what: String, done: () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(5.seconds) { while (!done()) delay(5.milliseconds) }
        } catch (late: kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError(what)
        }
    }
}

/** A worker that tells the test each call and control it gets, by its name and its target. */
@JsFun(
    """(heard) => ({ terminate: () => {}, postMessage: (m) => {
      const c = m.command || m.control || m;
      if (c.t === 'close') return;
      heard(c.t[0].toLowerCase() + c.t.slice(1) + (c.to === undefined ? '' : ' ' + c.to));
    } })""",
)
private external fun listeningWorker(heard: (String) -> Unit): JsAny

@JsFun(
    """() => { const s = { metadata: null, playbackState: 'none', handlers: {} };
      s.setActionHandler = (n, h) => { s.handlers[n] = h; };
      s.setPositionState = () => {};
      return s; }""",
)
private external fun fakeBrowserSession(): JsAny

@JsFun("(s) => s.metadata ? String(s.metadata.title) : ''")
private external fun titleOf(session: JsAny): String

@JsFun("(s) => (s.metadata && s.metadata.artwork && s.metadata.artwork.length) ? String(s.metadata.artwork[0].src) : ''")
private external fun coverOf(session: JsAny): String

@JsFun("(s, name) => { const press = s.handlers[name]; if (press) press({ action: name }); }")
private external fun press(session: JsAny, name: String)
