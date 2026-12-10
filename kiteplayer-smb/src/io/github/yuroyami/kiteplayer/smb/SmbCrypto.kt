package io.github.yuroyami.kiteplayer.smb

/** HMAC-SHA256 of the [parts] joined, from the platform's crypto library. */
internal expect fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray

/** HMAC-MD5 of the [parts] joined, from the platform's crypto library. */
internal expect fun hmacMd5(key: ByteArray, vararg parts: ByteArray): ByteArray

/** SHA-512 of the [parts] joined, from the platform's crypto library. */
internal expect fun sha512(vararg parts: ByteArray): ByteArray

/** AES in ECB mode with no padding over [data], whose size is a multiple of 16. */
internal expect fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray

/** AES in CBC mode with no padding over [data], whose size is a multiple of 16, from [iv]. */
internal expect fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray

/** [count] bytes from the platform's secure random source. */
internal expect fun secureRandomBytes(count: Int): ByteArray

/**
 * AES-128-GCM from the platform, or null where the platform has none. CommonCrypto has none, so
 * Apple platforms answer null and the reader offers only CCM there.
 */
internal expect val platformGcm: AeadCipher?

/** An authenticated cipher with a 16-byte tag. */
internal interface AeadCipher {
    /** The ciphertext of [plain] followed by its tag. */
    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray

    /** The plaintext of [sealed], a ciphertext followed by its tag, or null when the tag does not match. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray?
}

/** AES-CMAC of RFC 4493, composed from the platform's AES in CBC mode. */
internal fun aesCmac(key: ByteArray, message: ByteArray): ByteArray {
    val zero = ByteArray(16)
    val l = aesEcbEncrypt(key, zero)
    val k1 = doubled(l)
    val k2 = doubled(k1)
    val blocks = if (message.isEmpty()) 1 else (message.size + 15) / 16
    val complete = message.isNotEmpty() && message.size % 16 == 0
    val last = ByteArray(16)
    val lastStart = (blocks - 1) * 16
    if (complete) {
        for (i in 0 until 16) last[i] = (message[lastStart + i].toInt() xor k1[i].toInt()).toByte()
    } else {
        val tail = message.size - lastStart
        message.copyInto(last, 0, lastStart, message.size)
        last[tail] = 0x80.toByte()
        for (i in 0 until 16) last[i] = (last[i].toInt() xor k2[i].toInt()).toByte()
    }
    // Every block before the last goes through CBC in one call, and its last block is the chain.
    val chain = if (lastStart == 0) zero else aesCbcEncrypt(key, zero, message.copyOfRange(0, lastStart)).copyOfRange(lastStart - 16, lastStart)
    for (i in 0 until 16) last[i] = (last[i].toInt() xor chain[i].toInt()).toByte()
    return aesEcbEncrypt(key, last)
}

private fun doubled(block: ByteArray): ByteArray {
    val out = ByteArray(16)
    var carry = 0
    for (i in 15 downTo 0) {
        val value = block[i].toInt() and 0xFF
        out[i] = ((value shl 1) or carry).toByte()
        carry = value ushr 7
    }
    if ((block[0].toInt() and 0x80) != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
    return out
}

/**
 * AES-128-CCM as SMB 3 uses it: an 11-byte nonce, a 16-byte tag and a 4-byte length field (RFC
 * 3610, NIST SP 800-38C). Composed from the platform's AES: the counter blocks go through ECB in one
 * call, and the MAC through CBC in one call.
 */
internal object AesCcm : AeadCipher {
    private const val NONCE = 11
    private const val TAG = 16
    private const val LENGTH_BYTES = 15 - NONCE

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val tag = mac(key, nonce, aad, plain)
        val out = ByteArray(plain.size + TAG)
        val stream = keyStream(key, nonce, plain.size)
        for (i in plain.indices) out[i] = (plain[i].toInt() xor stream[16 + i].toInt()).toByte()
        for (i in 0 until TAG) out[plain.size + i] = (tag[i].toInt() xor stream[i].toInt()).toByte()
        return out
    }

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < TAG) return null
        val size = sealed.size - TAG
        val stream = keyStream(key, nonce, size)
        val plain = ByteArray(size)
        for (i in 0 until size) plain[i] = (sealed[i].toInt() xor stream[16 + i].toInt()).toByte()
        val tag = mac(key, nonce, aad, plain)
        var difference = 0
        for (i in 0 until TAG) difference = difference or ((tag[i].toInt() xor stream[i].toInt()) xor sealed[size + i].toInt())
        return if (difference and 0xFF == 0) plain else null
    }

    /** Counter block 0 for the tag, then blocks 1 and on for the payload, as one ECB call. */
    private fun keyStream(key: ByteArray, nonce: ByteArray, size: Int): ByteArray {
        require(nonce.size >= NONCE) { "AES-CCM needs an 11-byte nonce" }
        val blocks = 1 + (size + 15) / 16
        val counters = ByteArray(blocks * 16)
        for (b in 0 until blocks) {
            val at = b * 16
            counters[at] = (LENGTH_BYTES - 1).toByte()
            nonce.copyInto(counters, at + 1, 0, NONCE)
            counters[at + 12] = (b ushr 24).toByte()
            counters[at + 13] = (b ushr 16).toByte()
            counters[at + 14] = (b ushr 8).toByte()
            counters[at + 15] = b.toByte()
        }
        return aesEcbEncrypt(key, counters)
    }

    private fun mac(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val aadField = if (aad.isEmpty()) 0 else ((2 + aad.size + 15) / 16) * 16
        val payloadField = ((plain.size + 15) / 16) * 16
        val input = ByteArray(16 + aadField + payloadField)
        val flags = (if (aad.isEmpty()) 0 else 0x40) or (((TAG - 2) / 2) shl 3) or (LENGTH_BYTES - 1)
        input[0] = flags.toByte()
        nonce.copyInto(input, 1, 0, NONCE)
        input[12] = (plain.size ushr 24).toByte()
        input[13] = (plain.size ushr 16).toByte()
        input[14] = (plain.size ushr 8).toByte()
        input[15] = plain.size.toByte()
        if (aad.isNotEmpty()) {
            input[16] = (aad.size ushr 8).toByte()
            input[17] = aad.size.toByte()
            aad.copyInto(input, 18)
        }
        plain.copyInto(input, 16 + aadField)
        val chain = aesCbcEncrypt(key, ByteArray(16), input)
        return chain.copyOfRange(chain.size - 16, chain.size)
    }
}

/** The key derivation of NIST SP 800-108 in counter mode with HMAC-SHA256, 128 bits out, as SMB 3 uses it. */
internal fun smbKdf(key: ByteArray, label: ByteArray, context: ByteArray): ByteArray =
    hmacSha256(key, byteArrayOf(0, 0, 0, 1), label, byteArrayOf(0), context, byteArrayOf(0, 0, 0, 128.toByte())).copyOf(16)

/** MD4 of RFC 1320, which NTLM needs and no platform offers. A hash, not a cipher. */
internal fun md4(message: ByteArray): ByteArray {
    val bitLength = message.size.toLong() * 8
    val padded = ByteArray(((message.size + 8) / 64 + 1) * 64)
    message.copyInto(padded)
    padded[message.size] = 0x80.toByte()
    for (i in 0 until 8) padded[padded.size - 8 + i] = (bitLength ushr (8 * i)).toByte()
    var a = 0x67452301
    var b = 0xefcdab89.toInt()
    var c = 0x98badcfe.toInt()
    var d = 0x10325476
    val x = IntArray(16)
    for (chunk in 0 until padded.size / 64) {
        for (i in 0 until 16) {
            val at = chunk * 64 + i * 4
            x[i] = (padded[at].toInt() and 0xFF) or ((padded[at + 1].toInt() and 0xFF) shl 8) or
                ((padded[at + 2].toInt() and 0xFF) shl 16) or ((padded[at + 3].toInt() and 0xFF) shl 24)
        }
        val aa = a
        val bb = b
        val cc = c
        val dd = d
        fun f(x: Int, y: Int, z: Int) = (x and y) or (x.inv() and z)
        fun g(x: Int, y: Int, z: Int) = (x and y) or (x and z) or (y and z)
        fun h(x: Int, y: Int, z: Int) = x xor y xor z
        for (i in 0 until 16) {
            val s = intArrayOf(3, 7, 11, 19)[i % 4]
            when (i % 4) {
                0 -> a = (a + f(b, c, d) + x[i]).rotateLeft(s)
                1 -> d = (d + f(a, b, c) + x[i]).rotateLeft(s)
                2 -> c = (c + f(d, a, b) + x[i]).rotateLeft(s)
                else -> b = (b + f(c, d, a) + x[i]).rotateLeft(s)
            }
        }
        val order2 = intArrayOf(0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15)
        for (i in 0 until 16) {
            val s = intArrayOf(3, 5, 9, 13)[i % 4]
            val k = order2[i]
            when (i % 4) {
                0 -> a = (a + g(b, c, d) + x[k] + 0x5a827999).rotateLeft(s)
                1 -> d = (d + g(a, b, c) + x[k] + 0x5a827999).rotateLeft(s)
                2 -> c = (c + g(d, a, b) + x[k] + 0x5a827999).rotateLeft(s)
                else -> b = (b + g(c, d, a) + x[k] + 0x5a827999).rotateLeft(s)
            }
        }
        val order3 = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
        for (i in 0 until 16) {
            val s = intArrayOf(3, 9, 11, 15)[i % 4]
            val k = order3[i]
            when (i % 4) {
                0 -> a = (a + h(b, c, d) + x[k] + 0x6ed9eba1).rotateLeft(s)
                1 -> d = (d + h(a, b, c) + x[k] + 0x6ed9eba1).rotateLeft(s)
                2 -> c = (c + h(d, a, b) + x[k] + 0x6ed9eba1).rotateLeft(s)
                else -> b = (b + h(c, d, a) + x[k] + 0x6ed9eba1).rotateLeft(s)
            }
        }
        a += aa
        b += bb
        c += cc
        d += dd
    }
    val out = ByteArray(16)
    for ((index, word) in intArrayOf(a, b, c, d).withIndex()) {
        for (i in 0 until 4) out[index * 4 + i] = (word ushr (8 * i)).toByte()
    }
    return out
}
