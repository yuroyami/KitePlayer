package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A player that nobody closed (#1816). */
class DroppedPlayerTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val sound = CapturingOutput()
    private val before = KitePlayer.openPlayers

    @BeforeTest
    fun listen() = KiteLog.install { _, message -> lines += message }

    @AfterTest
    fun clean() {
        KiteLog.install(null)
        KiteLog.tracePlayers = false
        sound.close()
    }

    private fun film(): String = requireTestMedia(
        File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia", "sync1080p30.mp4").takeIf { it.isFile },
        "no sync1080p30.mp4 to play; run scripts/testmedia.sh",
    ).path

    private fun made() = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), sound)))

    private fun collectUntil(done: () -> Boolean): Boolean {
        repeat(100) {
            System.gc()
            if (done()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun said() = lines.filter { "never closed" in it }

    /** In a function of its own, so that no slot of the caller's stack holds the player. */
    private fun playAndDrop() = runBlocking {
        val player = made()
        player.open(MediaItem(film()))
        player.play()
        assertEquals(before + 1, KitePlayer.openPlayers)
    }

    private fun lanes() = Thread.getAllStackTraces().keys.count { it.name == "kiteplayer-dropped" }

    @Test
    fun aDroppedPlayerSaysSoAndClosesItself() {
        KiteLog.tracePlayers = true
        playAndDrop()
        assertTrue(collectUntil { said().isNotEmpty() }, "the player that nobody holds was not noticed")
        assertTrue(collectUntil { KitePlayer.openPlayers == before }, "it did not close")
        assertEquals(1, said().size)
        assertTrue("DroppedPlayerTest" in said().single(), said().single())
    }

    @Test
    fun aClosedPlayerSaysNothing() {
        runBlocking {
            made().closeAndAwait()
            made().close()
        }
        assertEquals(before, KitePlayer.openPlayers)
        val _ = collectUntil { false }
        assertEquals(emptyList(), said())
    }

    @Test
    fun noThreadStaysOnceEveryPlayerIsClosed() {
        repeat(20) {
            val player = made()
            assertTrue(lanes() >= 1)
            player.close()
        }
        if (before == 0) assertTrue(collectUntil { lanes() == 0 }, "the watcher stays")
    }

    @Test
    fun aPlayerInUseStaysOpen() = runBlocking {
        val player = made()
        player.open(MediaItem(film()))
        player.play()
        repeat(10) { System.gc(); Thread.sleep(20) }
        assertEquals(emptyList(), said())
        assertEquals(PlaybackStatus.Playing, player.state.value.status.takeIf { it != PlaybackStatus.Buffering } ?: PlaybackStatus.Playing)
        player.closeAndAwait()
    }
}
