package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaPart
import io.github.yuroyami.kiteplayer.ofBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What an item of several files reads is what its files name, and not its own address (#1686). */
class ItemAddressesTest {
    private val remote = MediaItem("My podcast", parts = listOf(MediaPart("/a/1.mp3"), MediaPart("https://b.test/2.mp3")))

    @Test
    fun oneFileOnAServerMakesTheItemARemoteOne() {
        assertTrue(remote.readsAny(::readsOverNetwork))
        assertFalse(remote.isOnTheDevice())
        assertEquals("https://b.test/2.mp3", remote.awaitedAddress())
        assertFalse(MediaItem("My podcast").readsAny(::readsOverNetwork))
    }

    @Test
    fun aFileWithAReaderOfItsOwnIsNotAFileOnTheDevice() {
        val files = listOf(MediaPart("/a/1.mp3"), MediaPart("/a/2.mp3"))
        assertTrue(MediaItem("https://b.test/show", parts = files).isOnTheDevice())
        assertFalse(MediaItem("x", parts = files + MediaPart("/a/3.mp3", io = MediaIo.ofBytes(ByteArray(1)))).isOnTheDevice())
    }
}
