package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertEquals

/** The text frames of an ID3 tag (#1416). */
class Id3TextsTest {
    private fun frame(id: String, body: ByteArray, flags: Int = 0) =
        id.encodeToByteArray() + byteArrayOf(0, 0, (body.size shr 7).toByte(), (body.size and 0x7F).toByte(), 0, flags.toByte()) + body

    private fun tag(version: Int, flags: Int, body: ByteArray) =
        "ID3".encodeToByteArray() + byteArrayOf(version.toByte(), 0, flags.toByte(), 0, 0, (body.size shr 7).toByte(), (body.size and 0x7F).toByte()) + body

    @Test
    fun eachEncodingReads() {
        val body = frame("TIT2", byteArrayOf(0, 'C'.code.toByte(), 0xE9.toByte())) +
            frame("TPE1", byteArrayOf(1, 0xFF.toByte(), 0xFE.toByte(), 0xE9.toByte(), 0, 0, 0)) +
            frame("TALB", byteArrayOf(2, 0, 0xE9.toByte())) +
            frame("TCON", byteArrayOf(3) + "\u00E9\u0000two".encodeToByteArray())
        assertEquals(mapOf("TIT2" to "C\u00E9", "TPE1" to "\u00E9", "TALB" to "\u00E9", "TCON" to "\u00E9; two"), id3Texts(tag(4, 0, body)))
    }

    @Test
    fun aTextOfTheStationsOwnIsUnderItsDescription() {
        val body = frame("PRIV", byteArrayOf(1, 2, 3)) + frame("TXXX", byteArrayOf(3) + "adId\u000042".encodeToByteArray()) +
            frame("TXXX", byteArrayOf(1, -1, -2, 'a'.code.toByte(), 0, 0, 0, -1, -2, 'b'.code.toByte(), 0))
        assertEquals(mapOf("TXXX:adId" to "42", "TXXX:a" to "b"), id3Texts(tag(3, 0, body)))
    }

    @Test
    fun anUnsynchronisedFrameReads() {
        // In UTF-16 the byte order mark FF FE is not touched, and a FF 00 pair has a zero added.
        val body = frame("TIT2", byteArrayOf(1, -1, -2, -1, 0, 0), flags = 0x02)
        assertEquals("\u00FF", id3Texts(tag(4, 0, body))["TIT2"])
    }

    @Test
    fun aTagOfVersionTwoReads() {
        val body = "TT2".encodeToByteArray() + byteArrayOf(0, 0, 3, 0) + "Hi".encodeToByteArray()
        assertEquals(mapOf("TT2" to "Hi"), id3Texts(tag(2, 0, body)))
    }

    @Test
    fun aDamagedTagGivesWhatItCan() {
        val body = frame("TIT2", byteArrayOf(3) + "one".encodeToByteArray()) + "TPE1".encodeToByteArray() + byteArrayOf(0x7F, 0x7F, 0x7F, 0x7F, 0, 0, 3)
        assertEquals(mapOf("TIT2" to "one"), id3Texts(tag(4, 0, body)))
        val whole = tag(4, 0x40, frame("TIT2", byteArrayOf(3, 65)))
        for (size in whole.indices) id3Texts(whole.copyOf(size))
        assertEquals(emptyMap(), id3Texts("not a tag at all".encodeToByteArray()))
    }
}
