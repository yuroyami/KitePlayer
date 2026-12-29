package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An album in one FLAC file with its cue sheet in the tag `CUESHEET`, as foobar2000 writes it (#1882). */
class CueSheetInsideTest {

    private fun sheet(one: String, two: String) =
        "PERFORMER \"The Band\"\r\nTITLE \"Two Songs\"\r\nFILE \"no such name.wav\" WAVE\r\n" +
            "  TRACK 01 AUDIO\r\n    TITLE \"$one\"\r\n    INDEX 01 00:00:00\r\n" +
            "  TRACK 02 AUDIO\r\n    TITLE \"$two\"\r\n    PERFORMER \"A Guest\"\r\n    INDEX 00 00:02:50\r\n    INDEX 01 00:03:00\r\n"

    /** The six seconds of the test media's FLAC with [tag] as its only comment. */
    private fun album(tag: ByteArray, ending: String = ".flac"): File? {
        val dir = formatMatrixMediaDir() ?: return null
        val flac = File(dir, "audio-flac.flac").takeIf { it.isFile } ?: error("testmedia is missing audio-flac.flac; run scripts/testmedia.sh")
        val bytes = flac.readBytes()
        fun size(n: Int) = ByteArray(4) { (n shr (8 * it)).toByte() }
        val comment = "CUESHEET=".encodeToByteArray() + tag
        val body = size(1) + "x".encodeToByteArray() + size(1) + size(comment.size) + comment
        // The stream info block stays first, and every other block goes.
        val info = 4 + 4 + 34
        var audio = 4
        while (true) {
            val last = bytes[audio].toInt() and 0x80 != 0
            audio += 4 + (1..3).fold(0) { all, at -> (all shl 8) or (bytes[audio + at].toInt() and 0xFF) }
            if (last) break
        }
        val header = byteArrayOf(0x84.toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte())
        val first = bytes.copyOfRange(0, info).also { it[4] = 0 }
        return File.createTempFile("kite-album", ending).apply {
            deleteOnExit()
            writeBytes(first + header + body + bytes.copyOfRange(audio, bytes.size))
        }
    }

    private fun <T> withPlayer(block: suspend (KitePlayer) -> T): T = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            block(player)
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun theFilePlaysAsItsSongsWithNoGap() {
        val file = album(sheet("One", "Two").encodeToByteArray()) ?: return
        withPlayer { player ->
            withTimeout(30.seconds) { player.openPlaylist(file.absolutePath) }
            val queue = player.state.value.queue
            assertEquals(listOf("One" to "The Band", "Two" to "A Guest"), queue.map { it.title to it.artist })
            assertEquals(listOf("Two Songs"), queue.map { it.album }.distinct())
            assertEquals(3000, player.state.value.duration?.inWholeMilliseconds)
            player.play()
            val seen = mutableListOf<PlaybackStatus>()
            withTimeout(20.seconds) {
                while (player.state.value.queueIndex == 0 || player.position() < 500.milliseconds) {
                    seen += player.state.value.status
                    delay(5.milliseconds)
                }
            }
            val after = seen.dropWhile { it != PlaybackStatus.Playing }.distinct()
            assertEquals(listOf(PlaybackStatus.Playing), after, "the songs join on the same reads")
        }
    }

    @Test
    fun oneItemHasAChapterForEachSong() {
        val file = album(sheet("One", "Two").encodeToByteArray()) ?: return
        withPlayer { player ->
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
            assertEquals(listOf("One" to 0.seconds, "Two" to 3.seconds), player.state.value.chapters.map { it.title to it.start })
            val told = player.inspect(MediaItem(file.absolutePath, headers = mapOf("a" to "b")))
            assertEquals(listOf("One", "Two"), told.songs.map { it.title })
            assertEquals(mapOf("a" to "b"), told.songs.first().headers)
            assertEquals(told.chapters, player.state.value.chapters)
        }
    }

    @Test
    fun anAddressWithoutAnEndingIsRead() {
        val file = album(sheet("Première", "Вторая песня").encodeToByteArray(), ending = "") ?: return
        withPlayer { player ->
            assertEquals(listOf("Première", "Вторая песня"), player.readPlaylist(file.absolutePath).map { it.title })
        }
    }

    @Test
    fun aSheetInAnOldCodePageNamesItsSongs() {
        val file = album(sheet("Первая песня", "Вторая песня").toByteArray(java.nio.charset.Charset.forName("windows-1251"))) ?: return
        withPlayer { player ->
            assertEquals(listOf("Первая песня", "Вторая песня"), player.readPlaylist(file.absolutePath).map { it.title })
        }
    }

    @Test
    fun aSongIsNoList() {
        val dir = formatMatrixMediaDir() ?: return
        withPlayer { player ->
            val refused = assertFailsWith<PlaybackException> { player.readPlaylist(File(dir, "audio-flac.flac").absolutePath) }
            assertTrue("no cue sheet" in refused.message.orEmpty(), refused.message)
            assertEquals(emptyList(), player.inspect(MediaItem(File(dir, "audio-flac.flac").absolutePath)).songs)
        }
    }
}
