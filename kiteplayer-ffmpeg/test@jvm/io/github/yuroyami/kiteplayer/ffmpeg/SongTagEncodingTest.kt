package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** An MP3 file whose tag was written in the code page of a computer and marked as Latin-1 (#1822). */
class SongTagEncodingTest {

    private fun synchsafe(size: Int) = ByteArray(4) { (size shr (7 * (3 - it)) and 0x7F).toByte() }

    private fun size(size: Int) = ByteArray(4) { (size shr (8 * (3 - it))).toByte() }

    private fun frame(id: String, body: ByteArray) = id.encodeToByteArray() + size(body.size) + ByteArray(2) + body

    private fun text(id: String, text: String, charset: String) =
        frame(id, byteArrayOf(0) + text.toByteArray(Charset.forName(charset)))

    /** Half a second of silent MPEG-1 Layer III frames after an ID3v2.3 tag with [frames]. */
    private fun song(frames: ByteArray): File {
        val silence = ByteArray(417).also { byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0xC4.toByte()).copyInto(it) }
        val tag = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0) + synchsafe(frames.size) + frames
        return File.createTempFile("kite-tags", ".mp3").apply {
            deleteOnExit()
            writeBytes(tag + (1..20).fold(ByteArray(0)) { all, _ -> all + silence })
        }
    }

    private fun opened(file: File, demux: DemuxPolicy = DemuxPolicy()): PlayerSnapshot = runBlocking {
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath, demux = demux)) }
            player.state.value
        } finally {
            player.closeAndAwait()
        }
    }

    @Test
    fun theTitleAndTheChaptersShowTheirLetters() {
        val chapter = frame(
            "CHAP",
            "one".encodeToByteArray() + byteArrayOf(0) + size(0) + size(400) + size(-1) + size(-1) +
                text("TIT2", "Вступление", "windows-1251"),
        )
        val file = song(text("TIT2", "Группа крови", "windows-1251") + text("TPE1", "Кино", "windows-1251") + chapter)
        val seen = opened(file)
        assertEquals("Группа крови", seen.metadata["title"])
        assertEquals("Кино", seen.metadata["artist"])
        assertEquals("Вступление", seen.chapters.single().title)
    }

    /** The song of [song] with a tag of version 1 at its end, which names no encoding at all. */
    private fun oldSong(title: String, artist: String, charset: String): File = song(ByteArray(0)).apply {
        fun field(text: String) = text.toByteArray(Charset.forName(charset)).copyOf(30)
        appendBytes("TAG".encodeToByteArray() + field(title) + field(artist) + ByteArray(65))
    }

    /** A tenth of a second of silence in a WAV file with an INFO list. */
    private fun wave(title: String, artist: String, charset: String): File {
        fun little(n: Int) = ByteArray(4) { (n shr (8 * it)).toByte() }
        fun chunk(id: String, body: ByteArray) = id.encodeToByteArray() + little(body.size) + body + ByteArray(body.size % 2)
        fun words(text: String) = text.toByteArray(Charset.forName(charset)) + byteArrayOf(0)
        val format = byteArrayOf(1, 0, 1, 0) + little(8000) + little(16000) + byteArrayOf(2, 0, 16, 0)
        val info = "INFO".encodeToByteArray() + chunk("INAM", words(title)) + chunk("IART", words(artist))
        val all = "WAVE".encodeToByteArray() + chunk("fmt ", format) + chunk("LIST", info) + chunk("data", ByteArray(1600))
        return File.createTempFile("kite-tags", ".wav").apply {
            deleteOnExit()
            writeBytes(chunk("RIFF", all))
        }
    }

    @Test
    fun aTagThatNamesNoEncodingShowsItsLetters() {
        for (make in listOf(::oldSong, ::wave)) {
            val seen = opened(make("Группа крови", "Кино", "windows-1251")).metadata
            assertEquals(listOf("Группа крови", "Кино"), listOf(seen["title"], seen["artist"]))
            assertEquals("Für Elise", opened(make("Für Elise", "Beethoven", "ISO-8859-1")).metadata["title"])
            assertEquals("Für Elise", opened(make("Für Elise", "Beethoven", "UTF-8")).metadata["title"])
            assertEquals("Don’t “Stop”", opened(make("Don’t “Stop”", "Someone", "windows-1252")).metadata["title"])
        }
    }

    @Test
    fun aNamedEncodingReadsAShortTitle() {
        val file = song(text("TIT2", "Кино", "windows-1251"))
        assertEquals("Êèíî", opened(file).metadata["title"])
        assertEquals("Кино", opened(file, DemuxPolicy(tagEncoding = "windows-1251")).metadata["title"])
    }

    @Test
    fun aLatinTitleStaysAsItIs() {
        assertEquals("Für Elise", opened(song(text("TIT2", "Für Elise", "ISO-8859-1"))).metadata["title"])
    }
}
