@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.view.DBusSessionBus
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.CapturingOutput
import io.github.yuroyami.kiteplayer.CoverSource
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ObservedBackend
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.requireTestMedia
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The media controls of a desktop show the picture the app gave the item, over the file's own or alone (#1681). */
class ItemCoverSessionTest {

    private fun media(name: String): File? = sequenceOf(
        System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, name) },
        File("testmedia/$name"),
        File("../testmedia/$name"),
    ).filterNotNull().firstOrNull { it.isFile }

    @Test
    fun theDesktopShowsTheAppsPicture() = runBlocking {
        // The session bus is of Linux, and so is the way to the number of this user.
        if (!File("/proc/self").exists()) return@runBlocking println("no /proc, so no session bus here")
        val withCover = requireTestMedia(media("audio-cover.mp3"), "no audio-cover.mp3; run scripts/testmedia.sh")
        val without = requireTestMedia(media("audio-mp3.mp3"), "no audio-mp3.mp3; run scripts/testmedia.sh")
        val picture = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3)
        for (file in listOf(withCover, without)) {
            assertContentEquals(picture, shownFor(MediaItem(file.absolutePath, cover = CoverSource.ofBytes(picture))) { it contentEquals picture }, file.name)
        }
        val own = shownFor(MediaItem(withCover.absolutePath)) { true }
        assertEquals(false, own == null || own contentEquals picture, "the file's own picture did not show")
    }

    /** What the card of the desktop shows for [item] once it holds a picture that [wanted] takes. */
    private suspend fun shownFor(item: MediaItem, wanted: (ByteArray) -> Boolean): ByteArray? {
        val output = CapturingOutput()
        val player = KitePlayer.create(PlayerConfig(backends = Backends(ObservedBackend(), output)))
        try {
            ServerSocketChannel.open().bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { listener ->
                SocketChannel.open(listener.localAddress).use { ours ->
                    val session = KitePlayerMediaSession(player, listener.accept())
                    val bus = Bus(ours)
                    bus.greet(DBusSessionBus.userNumber())
                    withTimeout(15.seconds) { player.open(item) }
                    var last: ByteArray? = null
                    val _ = withTimeoutOrNull(10.seconds) {
                        while (last?.let(wanted) != true) {
                            delay(20.milliseconds)
                            val metadata = bus.property("Metadata") as Map<*, *>
                            last = (metadata["mpris:artUrl"] as? String)?.let { url -> runCatching { File(URI(url)).readBytes() }.getOrNull() }
                        }
                    }
                    session.close()
                    return last
                }
            }
        } finally {
            withTimeout(10.seconds) { player.closeAndAwait() }
            output.close()
        }
    }
}
