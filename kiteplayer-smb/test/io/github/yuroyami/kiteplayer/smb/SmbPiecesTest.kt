package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.io.MediaIoException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The ciphers over data in pieces (#1342), and the reasons a viewer reads (#1323). */
class SmbPiecesTest {

    private val key = "2b7e151628aed2a6abf7158809cf4f3c".unhex()

    /** RFC 4493 example 4: a message of whole blocks, and example 3 with a last block that is not full. */
    @Test
    fun cmacOfAHeadAndABodyIsTheCmacOfBothTogether() {
        val message = ("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710").unhex()
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", aesCmac(key, message).hex())
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", aesCmac(key, message.copyOf(16), message, 16, 64).hex())
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", aesCmac(key, message, message, 0, 0).hex())
        assertEquals("dfa66747de9ae63030ca32611497c827", aesCmac(key, message.copyOf(16), message, 16, 40).hex())
        assertEquals("bb1d6929e95937287fa37d129b756746", aesCmac(key, ByteArray(0)).hex())
    }

    @Test
    fun aBodyOfAnySizeGivesTheSameSignatureInPieces() {
        val body = Random(1342).nextBytes(70_000)
        val head = Random(1).nextBytes(64)
        for (size in listOf(1, 15, 16, 17, 16_383, 16_384, 16_385, 32_768, 69_990)) {
            val whole = head + body.copyOfRange(5, 5 + size)
            assertContentEquals(aesCmac(key, whole), aesCmac(key, head, body, 5, 5 + size), "CMAC of $size bytes")
            assertContentEquals(hmacSha256(key, whole), hmacSha256(key, head, body, 5, 5 + size), "HMAC of $size bytes")
        }
    }

    @Test
    fun aMessageOpensWhereItStandsAndAChangedOneDoesNot() {
        val nonce = ByteArray(16) { it.toByte() }
        val aad = ByteArray(32) { (it * 3).toByte() }
        for (cipher in listOfNotNull(AesCcm, platformGcm)) {
            for (size in listOf(0, 1, 16, 16_384, 16_385, 40_000)) {
                val plain = Random(size).nextBytes(size)
                val frame = ByteArray(7) + cipher.seal(key, nonce, aad, plain) + ByteArray(5)
                val changed = frame.copyOf().also { it[7 + size / 2] = (it[7 + size / 2].toInt() xor 4).toByte() }
                assertTrue(cipher.openInPlace(key, nonce, aad, frame, 7, size), "$size bytes did not open")
                assertContentEquals(plain, frame.copyOfRange(7, 7 + size), "$size bytes")
                assertFalse(cipher.openInPlace(key, nonce, aad, changed, 7, size), "$size changed bytes opened")
            }
        }
    }

    @Test
    fun aReasonNeverNamesAClass() {
        assertEquals("the server's answer could not be read", SmbMediaIo.reasonOf(IllegalStateException("no")))
        assertEquals("gone", SmbMediaIo.reasonOf(MediaIoException("gone")))
        assertTrue("DFS" in SmbMediaIo.reasonOf(SmbStatusException(SmbClient.STATUS_PATH_NOT_COVERED, "file")))
    }

    /** Windows and Samba raise each letter on its own, so `ß` stays (#1483). */
    @Test
    fun aNameWithASharpSSignsInAsWindowsWritesIt() {
        val domain = "HOME"
        val expected = hmacMd5(md4("pw".utf16le()), "WEIß$domain".utf16le())
        assertContentEquals(expected, NtlmSignIn.ntowfV2("pw", "weiß", domain))
    }
}
