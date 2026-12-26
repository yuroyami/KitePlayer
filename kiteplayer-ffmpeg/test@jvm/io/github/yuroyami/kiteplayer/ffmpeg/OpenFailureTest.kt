package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.inspect
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

/** An open that the reader broke names the reader's failure, and not what FFmpeg then missed in the file. */
class OpenFailureTest {

    /** An MP4 file with its index at the end. */
    private val film: ByteArray by lazy {
        val dir = requireTestMedia(formatMatrixMediaDir(), "no testmedia directory; run scripts/testmedia.sh")
        File(dir, "movtext.mp4").also { requireTestMedia(it.isFile, "no movtext.mp4; run scripts/testmedia.sh") }.readBytes()
    }

    @Test
    fun aReadThatFailsIsNoFaultOfTheFile() = runBlocking<Unit> {
        val error = assertIs<PlaybackError.SourceUnavailable>(errorOf { BrokenIo(film, readsTo = film.size / 3) })
        assertEquals("card removed", generateSequence(error.cause) { it.cause }.last().message)
    }

    @Test
    fun aSeekThatFailsIsNoFaultOfTheFile() = runBlocking<Unit> {
        val error = assertIs<PlaybackError.SourceUnavailable>(errorOf { BrokenIo(film, seeks = false) })
        assertEquals("card removed", generateSequence(error.cause) { it.cause }.last().message)
    }

    @Test
    fun aThumbnailNamesTheReaderToo() = runBlocking<Unit> {
        val item = MediaItem("film.mp4", io = { BrokenIo(film, readsTo = film.size / 3) })
        val failure = assertIs<PlaybackException>(runCatching { Thumbnails.at(item, listOf(Duration.ZERO)) }.exceptionOrNull())
        assertIs<PlaybackError.SourceUnavailable>(failure.error)
    }

    @Test
    fun aCutFileIsStillNoMedia() = runBlocking<Unit> {
        assertIs<PlaybackError.NotMedia>(errorOf { BrokenIo(film.copyOf(film.size / 3)) })
    }

    @Test
    fun anIndexAtTheEndOfASourceThatCannotSeekIsNamed() = runBlocking<Unit> {
        val item = MediaItem("film.mp4", io = { BrokenIo(film, seekable = false) })
        val failure = runCatching { KiteFFmpegMediaBackend().open(item).close() }.exceptionOrNull()
        assertIs<PlaybackError.SourceNotSeekable>(assertIs<PlaybackException>(failure).error)
        // Its tracks and its length need no way back.
        assertTrue(inspect(item, KiteFFmpegMediaBackend()).tracks.all.isNotEmpty())
        assertIs<PlaybackError.NotMedia>(errorOf { BrokenIo(film.copyOf(film.size / 3), seekable = false) })
    }

    @Test
    fun anIndexAtTheStartNeedsNoSeek() = runBlocking<Unit> {
        val ffmpeg = requireTestMedia(ffmpegCli, "no ffmpeg on PATH")
        val dir = createTempDirectoryFor("faststart")
        try {
            val whole = File(dir, "in.mp4").also { it.writeBytes(film) }
            val out = File(dir, "out.mp4")
            val made = ProcessBuilder(ffmpeg, "-v", "error", "-i", whole.path, "-c", "copy", "-movflags", "+faststart", out.path).inheritIO().start()
            assertEquals(0, made.waitFor())
            val bytes = out.readBytes()
            val seen = inspect(MediaItem("film.mp4", io = { BrokenIo(bytes, seekable = false) }), KiteFFmpegMediaBackend())
            assertTrue(seen.tracks.all.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun createTempDirectoryFor(name: String): File = kotlin.io.path.createTempDirectory(name).toFile()

    private suspend fun errorOf(io: () -> MediaIo): PlaybackError {
        val failure = runCatching { inspect(MediaItem("film.mp4", io = { io() }), KiteFFmpegMediaBackend()) }.exceptionOrNull()
        return assertIs<PlaybackException>(failure, "was $failure").error
    }

    /** [bytes] that fail past [readsTo], and at each seek without [seeks]. */
    private class BrokenIo(
        private val bytes: ByteArray,
        private val readsTo: Int = Int.MAX_VALUE,
        private val seeks: Boolean = true,
        override val seekable: Boolean = true,
    ) : MediaIo {
        private var position = 0
        override val size: Long = bytes.size.toLong()
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= readsTo) throw IOException("card removed")
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position, readsTo - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }
        override suspend fun seek(position: Long) {
            if (!seeks || !seekable) throw IOException("card removed")
            this.position = position.toInt()
        }
        override fun close() = Unit
    }
}
