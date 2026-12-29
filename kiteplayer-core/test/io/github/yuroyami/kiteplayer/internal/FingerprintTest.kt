package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/** The hash by which subtitle sites match a film (#1633). */
class FingerprintTest {
    private class Bytes(override val size: Long?, override val seekable: Boolean = true, private val at: (Long) -> Byte) : MediaIo {
        private var position = 0L
        var readBytes = 0L

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            // Short reads, as a network gives them.
            val count = minOf(length.toLong(), 1_000, (size ?: Long.MAX_VALUE) - position).toInt()
            if (count <= 0) return -1
            repeat(count) { into[offset + it] = at(position + it) }
            position += count
            readBytes += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position
        }

        override fun close() {}
    }

    private suspend fun MediaIo.taken() = fingerprint { into, offset -> read(into, offset, into.size - offset) }

    /** Bytes that never repeat a word: each word counts up from its place in the file. */
    private fun counted(at: Long): Byte = if (at % 8 < 3) (at / 8 shr (at % 8 * 8).toInt()).toByte() else 0

    private fun hex(sum: Long) = sum.toULong().toString(16).padStart(16, '0')

    @Test
    fun theHashIsTheSizeAndTheWordsOfBothEnds() = runTest {
        // Words 0 to 8191 at the start and 16384 to 24575 at the end.
        val size = 196_608L
        val reader = Bytes(size) { counted(it) }
        val taken = reader.taken()!!
        assertEquals(hex(size + (0L..8191L).sum() + (16_384L..24_575L).sum()), taken.hash)
        assertEquals(size, taken.size)
        assertEquals(131_072, reader.readBytes, "only the two ends are read")
    }

    @Test
    fun theWordsAreLittleEndianAndTheSumWrapsRound() = runTest {
        val size = 200_000L
        val words = Bytes(size) { if (it == 0L) 1 else if (it == size - 1) -1 else 0 }.taken()!!
        assertEquals("ff00000000030d41", words.hash)
        // A word of all ones takes one away.
        assertEquals(hex(size - 1 + 2), Bytes(size) { if (it < 8) -1 else if (it == size - 8) 2 else 0 }.taken()!!.hash)
    }

    /** The sites refuse these, since version 2 of the published hash. */
    @Test
    fun aFileThatWouldMatchTheWrongFilmHasNoHash() = runTest {
        assertNull(Bytes(131_071) { counted(it) }.taken(), "too small")
        assertNull(Bytes(200_000) { if (it < 100_000) counted(it) else 0 }.taken(), "its end is not there yet")
        assertNull(Bytes(200_000) { if (it < 100_000) (it % 8).toByte() else counted(it) }.taken(), "one pattern at its start")
        assertNull(Bytes(200_000) { if (it < 8) -1 else if (it == 199_992L) 1 else 0 }.taken(), "its ends add nothing")
    }

    @Test
    fun whatHasNoSuchBytesHasNoHash() = runTest {
        assertNull(Bytes(null) { counted(it) }.taken(), "no size")
        assertNull(Bytes(200_000, seekable = false) { counted(it) }.taken(), "not seekable")
        for (head in listOf("#EXTM3U\n#EXT-X-VERSION:3", "\uFEFF<?xml version", "<MPD xmlns")) {
            val bytes = head.encodeToByteArray()
            assertNull(Bytes(200_000) { bytes.getOrElse(it.toInt()) { _ -> counted(it) } }.taken(), head)
        }
    }

    @Test
    fun aNameSaysTheTitleAndTheEpisode() {
        assertEquals("Show.S02E05", titleFromName("/films/Show.S02E05.mkv"))
        assertEquals("a film", titleFromName("https://a.test/x/a film.mp4?token=1/2"))
        assertNull(titleFromName("/"))
        assertEquals(2 to 5, episodeIn("Show.S02E05.1080p"))
        assertEquals(1 to 12, episodeIn("show s1 e12"))
        assertEquals(3 to 7, episodeIn("Show 3x07 Name"))
        for (name in listOf("Film 16x9", "Film 1920x1080", "Stars2e3", "Film 2026")) assertNull(episodeIn(name), name)
    }
}
