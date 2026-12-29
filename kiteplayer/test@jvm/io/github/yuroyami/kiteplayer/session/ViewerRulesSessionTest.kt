@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusPath
import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.view.DBusVariant
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.CapturingOutput
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ObservedBackend
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.ViewerCheck
import io.github.yuroyami.kiteplayer.ViewerRules
import io.github.yuroyami.kiteplayer.ViewerSeeking
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Every press of a Linux desktop on a course that must be watched in full (#1810). */
class ViewerRulesSessionTest {

    private fun media(name: String): File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, name) },
        File("testmedia/$name"),
        File("../testmedia/$name"),
    ).filterNotNull().firstOrNull { it.isFile }

    @Test
    fun theDesktopGoesNoFurtherThanTheFurthestPlace() = runBlocking {
        if (!File("/proc/self").exists()) return@runBlocking println("no /proc, so no session bus here")
        val film = requireTestMedia(media("audio-mp3.mp3"), "no audio-mp3.mp3; run scripts/testmedia.sh").absolutePath
        val output = CapturingOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output)))
        try {
            ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { listener ->
                SocketChannel.open(listener.localAddress).use { ours ->
                    KitePlayerMediaSession(player, listener.accept()).use {
                        val bus = Bus(ours)
                        bus.greet(DBusSessionBus.userNumber())
                        val rules = ViewerRules(ViewerSeeking.UpToFurthest, fasterSpeed = false)
                        withTimeout(15.seconds) { player.openQueue(listOf(MediaItem(film, viewerRules = rules), MediaItem(film, id = "second"))) }
                        player.setFurthestPosition(1.seconds)
                        withTimeout(10.seconds) { player.progress.first { it.furthest == 1.seconds } }
                        val track = (bus.property("Metadata") as Map<*, *>)["mpris:trackid"] as DBusPath
                        assertEquals(listOf(true, false, 1.0), listOf("CanSeek", "CanGoNext", "MaximumRate").map(bus::property))

                        bus.call(MprisServer.PLAYER, "SetPosition", track, 500_000L)
                        near(player, 500.milliseconds)
                        bus.call(MprisServer.PLAYER, "SetPosition", track, 2_500_000L)
                        near(player, 1.seconds)
                        bus.call(MprisServer.PLAYER, "Seek", -700_000L)
                        near(player, 300.milliseconds)
                        bus.call(MprisServer.PLAYER, "Seek", 5_000_000L)
                        near(player, 1.seconds)
                        bus.call("org.freedesktop.DBus.Properties", "Set", MprisServer.PLAYER, "Rate", DBusVariant(2.0))
                        bus.call(MprisServer.PLAYER, "Next")
                        delay(500)
                        assertEquals(0 to 1.0, player.state.value.queueIndex to player.state.value.speed)

                        player.setFurthestPosition(player.state.value.duration!!)
                        withTimeout(10.seconds) { player.progress.first { it.furthest > 1.seconds } }
                        assertEquals(true, bus.property("CanGoNext"))
                        bus.call(MprisServer.PLAYER, "Next")
                        val _ = withTimeout(10.seconds) { player.state.first { it.queueIndex == 1 } }
                    }
                }
            }
        } finally {
            withTimeout(10.seconds) { player.closeAndAwait() }
            output.close()
        }
    }

    /** A press on the desktop's own controls says that somebody still watches (#1790). */
    @Test
    fun aPressOnTheDesktopAnswersTheQuestion() = runBlocking {
        if (!File("/proc/self").exists()) return@runBlocking println("no /proc, so no session bus here")
        val film = requireTestMedia(media("audio-mp3.mp3"), "no audio-mp3.mp3; run scripts/testmedia.sh").absolutePath
        val output = CapturingOutput()
        val check = ViewerCheck(after = 500.milliseconds, wait = 60.seconds)
        val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output), viewerCheck = check))
        try {
            ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { listener ->
                SocketChannel.open(listener.localAddress).use { ours ->
                    KitePlayerMediaSession(player, listener.accept()).use {
                        val bus = Bus(ours)
                        bus.greet(DBusSessionBus.userNumber())
                        withTimeout(15.seconds) { player.open(MediaItem(film)) }
                        player.play()
                        val _ = withTimeout(10.seconds) { player.state.first { it.asksViewer } }
                        bus.call("org.freedesktop.DBus.Properties", "Set", MprisServer.PLAYER, "Volume", DBusVariant(0.5))
                        val _ = withTimeout(2.seconds) { player.state.first { !it.asksViewer && it.playRequested } }
                    }
                }
            }
        } finally {
            withTimeout(10.seconds) { player.closeAndAwait() }
            output.close()
        }
    }

    private suspend fun near(player: KitePlayer, place: Duration) {
        delay(400)
        assertTrue((player.position() - place).absoluteValue < 60.milliseconds, "at ${player.position()} and not at $place")
    }
}
