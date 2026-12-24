package io.github.yuroyami.kiteplayer.network

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals

class Aes128CtrTest {

    private fun bytes(hex: String): ByteArray {
        val digits = hex.filter { !it.isWhitespace() }
        return ByteArray(digits.length / 2) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    // NIST SP 800-38A, F.5.1 and F.5.2, CTR-AES128.
    private val key = bytes("2b7e151628aed2a6abf7158809cf4f3c")
    private val counter = bytes("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
    private val plain = bytes("6bc1bee22e409f96e93d7e117393172a ae2d8a571e03ac9c9eb76fac45af8e51 30c81c46a35ce411e5fbc1191a0a52ef f69f2445df4f9b17ad2b417be66c3710")
    private val encrypted = bytes("874d6191b620e3261bef6864990db6ce 9806f66b7970fdff8617187bb9fffdff 5ae4df3edbd5d35e5b4f09020db03eab 1e031dda2fbe03d1792170a0f3009cee")

    @Test
    fun fourBlocksGiveTheNistVectorBothWays() {
        assertContentEquals(encrypted, Aes128Ctr.crypt(plain, key, counter))
        assertContentEquals(plain, Aes128Ctr.crypt(encrypted, key, counter))
    }

    @Test
    fun theKotlinCipherAloneMatchesTheNistVector() {
        assertContentEquals(plain, Aes128Ctr.cryptBlocks(encrypted, key, counter))
    }

    @Test
    fun dataThatEndsInsideABlockIsWhole() {
        for (size in listOf(0, 1, 15, 16, 17, 63)) assertContentEquals(plain.copyOf(size), Aes128Ctr.crypt(encrypted.copyOf(size), key, counter), "$size bytes")
    }

    @Test
    fun thePlatformCipherAgreesWithTheKotlinOne() {
        val random = Random(1514)
        repeat(40) { round ->
            val key = random.nextBytes(16)
            val counter = random.nextBytes(16)
            val data = random.nextBytes(7 * round + 1)
            val platform = platformAesCtr(data, key, counter) ?: return
            assertContentEquals(Aes128Ctr.cryptBlocks(data, key, counter), platform, "round $round")
        }
    }

    /** The count wraps inside its own 8 bytes, where a plain 128 bit counter would carry on (ISO/IEC 23001-7, 9.2). */
    @Test
    fun theCounterWrapsWithoutACarry() {
        val head = bytes("00112233445566ff")
        val last = head + bytes("fffffffffffffffe")
        val data = Random(23001).nextBytes(75)
        val expected = Aes128Ctr.crypt(data.copyOf(32), key, last) + Aes128Ctr.crypt(data.copyOfRange(32, 75), key, head + ByteArray(8))
        assertContentEquals(expected, Aes128Ctr.crypt(data, key, last))
        assertContentEquals(expected, Aes128Ctr.cryptBlocks(data, key, last))
    }
}
