package io.github.yuroyami.kiteplayer.internal

import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** How much of a local subtitle file is read, by how the file begins (#1094). */
class ExternalTextJvmTest {

    private val file: File = File.createTempFile("kite-subtitle", ".sup")

    @AfterTest
    fun clean() {
        file.delete()
    }

    private fun fileOf(head: ByteArray, size: Long): File {
        RandomAccessFile(file, "rw").use { it.setLength(0); it.write(head); it.setLength(size) }
        return file
    }

    private val bluRay = byteArrayOf('P'.code.toByte(), 'G'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0x16)

    @Test
    fun aFilmOfPicturesIsReadAndAFilmIsNot() {
        val large = 40L * 1024 * 1024
        val read = assertIs<ExternalFile.Read>(readExternalFile(fileOf(bluRay, large).path))
        assertEquals(large, read.bytes.size.toLong())
        assertContentEquals(bluRay, read.bytes.copyOf(bluRay.size))
        assertIs<ExternalFile.Read>(readExternalFile(fileOf(byteArrayOf(0, 0, 1, 0xBA.toByte()), large).path))
        assertIs<ExternalFile.TooLarge>(readExternalFile(fileOf("PG-13 words".encodeToByteArray(), large).path))
        assertIs<ExternalFile.TooLarge>(readExternalFile(fileOf(bluRay, MAX_PICTURE_SUBTITLE_BYTES + 1L).path))
    }

    @Test
    fun aSmallFileIsReadWhole() {
        val text = "1\n".encodeToByteArray()
        assertContentEquals(text, assertIs<ExternalFile.Read>(readExternalFile(fileOf(text, text.size.toLong()).path)).bytes)
        assertEquals(0, assertIs<ExternalFile.Read>(readExternalFile(fileOf(ByteArray(0), 0).path)).bytes.size)
    }
}
