package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * AES-128 in counter mode, as NIST SP 800-38A describes it, with the block counter of Common
 * Encryption (ISO/IEC 23001-7): the last 8 bytes of the counter block count, and they start again
 * from zero without a carry into the first 8.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public object Aes128Ctr {
    private const val BLOCK = 16

    /** [data] encrypted or decrypted, which are the same act here, with [key] from the counter block [counter] on. */
    public fun crypt(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray {
        require(key.size == BLOCK) { "an AES-128 key has 16 bytes, not ${key.size}" }
        require(counter.size == BLOCK) { "a counter block has 16 bytes, not ${counter.size}" }
        // A platform's cipher carries into the first 8 bytes, so the data is cut where the count wraps.
        var low = 0UL
        for (i in 8 until BLOCK) low = (low shl 8) or (counter[i].toULong() and 0xFFUL)
        val left = 0UL - low
        val blocks = ((data.size + BLOCK - 1) / BLOCK).toULong()
        if (low == 0UL || blocks <= left) return run(data, key, counter)
        val cut = left.toInt() * BLOCK
        return run(data.copyOf(cut), key, counter) + run(data.copyOfRange(cut, data.size), key, counter.copyOf(8).copyOf(BLOCK))
    }

    private fun run(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray =
        platformAesCtr(data, key, counter) ?: cryptBlocks(data, key, counter)

    /** [crypt] in Kotlin, for a platform without a cipher. Also the test's reference. */
    internal fun cryptBlocks(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray {
        val cipher = Aes128Cbc.BlockCipher(key)
        val block = counter.copyOf()
        val stream = ByteArray(BLOCK)
        val out = ByteArray(data.size)
        for (at in data.indices step BLOCK) {
            cipher.encrypt(block, stream)
            for (i in at until minOf(at + BLOCK, data.size)) out[i] = (data[i].toInt() xor stream[i - at].toInt()).toByte()
            var i = BLOCK - 1
            while (i >= 8 && ++block[i] == 0.toByte()) i--
        }
        return out
    }
}

/**
 * [data] through AES-128-CTR of the platform's own cipher, from the counter block [counter] on, or
 * null where the platform has none to offer. The last 8 bytes of the counter never wrap in one call.
 */
internal expect fun platformAesCtr(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray?
