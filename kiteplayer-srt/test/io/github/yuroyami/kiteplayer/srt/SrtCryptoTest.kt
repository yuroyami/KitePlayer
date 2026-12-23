package io.github.yuroyami.kiteplayer.srt

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The platform crypto against the published test vectors, and the key material built on it. */
class SrtCryptoTest {

    /** The key libsrt makes of a passphrase in UTF-8 with a letter outside ASCII (#1484). */
    @Test
    fun aPassphraseWithAnAccentGivesTheKeyOfItsBytes() {
        val salt = ByteArray(8) { (it + 1).toByte() }
        assertEquals("417d9612114b1dc5cf7e2ce3d0d6ea16", pbkdf2HmacSha1("cl\u00e9-du-studio".encodeToByteArray(), salt, 2048, 16).hex())
    }

    @Test
    fun pbkdf2MatchesRfc6070() {
        val key = pbkdf2HmacSha1("password".encodeToByteArray(), "salt".encodeToByteArray(), 2, 20)
        assertEquals("ea6c014dc72d6f8ccd1ed92ace1d41f0d8de8957", key.hex())
    }

    @Test
    fun keyWrapMatchesRfc3394() {
        val kek = "000102030405060708090A0B0C0D0E0F".unhex()
        val key = "00112233445566778899AABBCCDDEEFF".unhex()
        val wrapped = aesKeyWrap(kek, key)
        assertEquals("1fa68b0a8112b447aef34bd8fb5a7b829d3e862371d2cfe5", wrapped.hex())
        assertContentEquals(key, aesKeyUnwrap(kek, wrapped))
    }

    @Test
    fun keyUnwrapRefusesAnotherKek() {
        val wrapped = "1FA68B0A8112B447AEF34BD8FB5A7B829D3E862371D2CFE5".unhex()
        assertNull(aesKeyUnwrap("000102030405060708090A0B0C0D0E0E".unhex(), wrapped))
    }

    @Test
    fun ctrMatchesNistSp80038a() {
        val data = "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51".unhex()
        aesCtr("2b7e151628aed2a6abf7158809cf4f3c".unhex()).apply("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff".unhex(), data, 0, data.size)
        assertEquals("874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff", data.hex())
    }

    @Test
    fun ctrWorksInsideAnArray() {
        val data = ByteArray(40)
        val plain = "6bc1bee22e409f96e93d7e117393172a".unhex()
        plain.copyInto(data, 7)
        aesCtr("2b7e151628aed2a6abf7158809cf4f3c".unhex()).apply("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff".unhex(), data, 7, 16)
        assertEquals("874d6191b620e3261bef6864990db6ce", data.copyOfRange(7, 23).hex())
        assertEquals(0, data[6].toInt())
        assertEquals(0, data[23].toInt())
    }

    @Test
    fun keyMaterialRoundTripsAndUnwrapsWithItsPassphrase() {
        for (length in listOf(16, 24, 32)) {
            val (material, key) = KeyMaterial.create("kiteplayer-secret", length)
            val decoded = assertNotNull(KeyMaterial.decode(material.encode()))
            assertEquals(1, decoded.keyFlags)
            assertEquals(length, decoded.keyLength)
            assertContentEquals(key, decoded.unwrap("kiteplayer-secret")?.single())
            assertNull(decoded.unwrap("another-secret"))
        }
    }

    @Test
    fun keyMaterialHasTheLayoutOfLibsrt() {
        val material = KeyMaterial(1, ByteArray(16) { it.toByte() }, 16, ByteArray(24) { 0x55 })
        val bytes = material.encode()
        assertEquals(56, bytes.size)
        assertEquals("12202901000000000200020000000404", bytes.copyOfRange(0, 16).hex())
    }

    @Test
    fun aPayloadDecryptsWithTheCounterOfItsSequence() {
        val (material, key) = KeyMaterial.create("kiteplayer-secret", 16)
        val packet = ByteArray(Srt.HEADER + 188)
        packet.putWord(0, 123456)
        packet.putWord(4, 1 shl 27)
        val plain = ByteArray(188) { (it * 7).toByte() }
        plain.copyInto(packet, Srt.HEADER)
        aesCtr(key).apply(PayloadKeys.counter(packet, material.salt), packet, Srt.HEADER, 188)

        val keys = PayloadKeys()
        assertEquals(true, keys.load(material, "kiteplayer-secret"))
        assertEquals(true, keys.decrypt(packet, packet.size))
        assertContentEquals(plain, packet.copyOfRange(Srt.HEADER, packet.size))
    }
}

internal fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

internal fun String.unhex(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
