package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaContainer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a source says of an item that the app's own reader opens, and what it asks that reader. */
class ItemReaderTest {

    private val media = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
        .first { File(it, "hls").isDirectory }.absoluteFile

    /** Gives the first [slowTo] bytes of [io] a few at a time, as a connection can. */
    private class SlowStart(private val io: MediaIo, override val contentType: String, private val slowTo: Int = 200) : MediaIo by io {
        private var given = 0L
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int =
            io.read(into, offset, if (given < slowTo) minOf(length, 16) else length).also { given += maxOf(it, 0) }
    }

    /** The document type of a WebM file is about 30 bytes into it (#1776). */
    @Test
    fun aReaderThatGivesFewBytesAtATimeNamesTheFileTheSame() = runBlocking {
        val bytes = File(media, "vp9.webm").readBytes()
        val item = MediaItem("app://film", io = MediaIoFactory { SlowStart(MediaIo.ofBytes(bytes).open(), "video/webm") })
        openItem(item).toSource().use { source ->
            assertEquals(MediaContainer.WebM, source.container)
            assertEquals(bytes.size.toLong(), source.sizeBytes)
        }
    }

    /** The bytes that the reader has are the list, and the film is in the files that it names (#1776). */
    @Test
    fun aListOfFilesHasNoSize() = runBlocking {
        val list = "ffconcat version 1.0\nfile '${File(media, "sync1080p30.mp4").path}'\n"
        val item = MediaItem("app://list", io = MediaIo.ofBytes(list.encodeToByteArray()), formatHint = "concat", openOptions = mapOf("safe" to "0", "protocol_whitelist" to "file,crypto,data"))
        openItem(item).toSource().use { source ->
            assertTrue(source.streams.isNotEmpty())
            assertNull(source.sizeBytes)
        }
    }

    /** The app may have let go of what its reader needs, once the player closed it (#1590). */
    @Test
    fun aClosedSourceAsksItsReaderForNothing() = runBlocking {
        val asked = mutableListOf<String>()
        class InFolder(private val file: File, private val io: MediaIo) : MediaIo by io {
            override val location: String get() = "app://film/${file.name}"
            override suspend fun openRelated(uri: String): MediaIo? {
                asked += uri.substringAfterLast('/')
                val named = File(file.parentFile, uri.substringAfterLast('/'))
                return InFolder(named, MediaIo.ofBytes(named.readBytes()).open())
            }
            override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = openRelated(uri)?.also { it.seek(offset) }
        }
        val playlist = File(media, "hls/ts-0.m3u8")
        val item = MediaItem("app://film/ts-0.m3u8", io = MediaIoFactory { InFolder(playlist, MediaIo.ofBytes(playlist.readBytes()).open()) })
        val source = openItem(item).toSource()
        assertNotNull(source.openRelated("app://film/ts-0.m3u8")).close()
        source.close()
        asked.clear()
        assertFails { source.openRelated("app://film/ts-0.m3u8")?.close() }
        assertEquals(emptyList(), asked)
    }
}
