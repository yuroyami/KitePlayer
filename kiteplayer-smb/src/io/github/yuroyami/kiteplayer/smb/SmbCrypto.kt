package io.github.yuroyami.kiteplayer.smb

/** HMAC-SHA256 of the [parts] joined, from the platform's crypto library. */
internal expect fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray

/** HMAC-SHA256 of [head] and then the bytes of [body] from [from] to [to], with no copy of them. */
internal expect fun hmacSha256(key: ByteArray, head: ByteArray, body: ByteArray, from: Int, to: Int): ByteArray

/** HMAC-MD5 of the [parts] joined, from the platform's crypto library. */
internal expect fun hmacMd5(key: ByteArray, vararg parts: ByteArray): ByteArray

/** SHA-512 of the [parts] joined, from the platform's crypto library. */
internal expect fun sha512(vararg parts: ByteArray): ByteArray

/** AES in ECB mode with no padding over [data], whose size is a multiple of 16. */
internal expect fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray

/** AES encryption with [key] and no padding, in CBC mode from a zero vector, or in ECB mode. */
internal expect fun aesStream(key: ByteArray, cbc: Boolean): AesStream

/** AES over data that comes in pieces, so no array has to hold all of it (#1342). */
internal interface AesStream : AutoCloseable {
    /** Encrypts [count] bytes of [data] from [from] into the start of [into]. [count] is a multiple of 16. */
    fun update(data: ByteArray, from: Int, count: Int, into: ByteArray)
}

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

    /**
     * Decrypts the [size] bytes of [data] from [from] where they stand. Their tag follows them. False
     * when the tag does not match, and what stands there is then worth nothing.
     */
    fun openInPlace(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, from: Int, size: Int): Boolean
}

/** The plaintext of [sealed], a ciphertext followed by its tag, or null when the tag does not match. */
internal fun AeadCipher.open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? {
    if (sealed.size < 16) return null
    val data = sealed.copyOf()
    return if (openInPlace(key, nonce, aad, data, 0, sealed.size - 16)) data.copyOf(sealed.size - 16) else null
}

/** How much goes through the cipher at once: a multiple of 16. */
private const val PIECE = 16_384

/** AES-CMAC of RFC 4493, composed from the platform's AES in CBC mode. */
internal fun aesCmac(key: ByteArray, message: ByteArray): ByteArray = aesCmac(key, ByteArray(0), message, 0, message.size)

/**
 * AES-CMAC of [head], whose size is a multiple of 16, and then the bytes of [body] from [from] to
 * [to]. The bytes go through the cipher in pieces, so none of them is copied into a message (#1342).
 */
internal fun aesCmac(key: ByteArray, head: ByteArray, body: ByteArray, from: Int, to: Int): ByteArray {
    require(head.size % 16 == 0) { "the first part of the message must fill its blocks" }
    val length = to - from
    val k1 = doubled(aesEcbEncrypt(key, ByteArray(16)))
    // The last block, whole or not, is mixed with a subkey. It is in the head when the body is empty.
    val last = ByteArray(16)
    val lastSize: Int
    if (length > 0) {
        lastSize = (length - 1) % 16 + 1
        body.copyInto(last, 0, to - lastSize, to)
    } else {
        lastSize = minOf(16, head.size)
        head.copyInto(last, 0, head.size - lastSize, head.size)
    }
    if (lastSize < 16) last[lastSize] = 0x80.toByte()
    val subkey = if (lastSize == 16) k1 else doubled(k1)
    for (i in 0 until 16) last[i] = (last[i].toInt() xor subkey[i].toInt()).toByte()
    val out = ByteArray(PIECE)
    aesStream(key, cbc = true).use { cbc ->
        cbc.run(head, 0, if (length > 0) head.size else head.size - lastSize, out)
        if (length > 0) cbc.run(body, from, length - lastSize, out)
        cbc.update(last, 0, 16, out)
    }
    return out.copyOf(16)
}

/** Sends [count] bytes of [data] from [from] through the cipher, for its chain only. */
private fun AesStream.run(data: ByteArray, from: Int, count: Int, out: ByteArray) {
    var done = 0
    while (done < count) {
        val size = minOf(out.size, count - done)
        update(data, from + done, size, out)
        done += size
    }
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
 * 3610, NIST SP 800-38C). Composed from the platform's AES: the counter blocks go through ECB and the
 * MAC through CBC, both in pieces of 16 KiB.
 */
internal object AesCcm : AeadCipher {
    private const val NONCE = 11
    private const val TAG = 16
    private const val LENGTH_BYTES = 15 - NONCE

    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
        val out = plain.copyOf(plain.size + TAG)
        run(key, nonce, aad, out, 0, plain.size, encrypts = true).copyInto(out, plain.size)
        return out
    }

    override fun openInPlace(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, from: Int, size: Int): Boolean =
        sameBytes(run(key, nonce, aad, data, from, size, encrypts = false), data, from + size)

    /** Turns the [size] bytes of [data] from [from] into the other form where they stand, and answers their tag. */
    private fun run(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, from: Int, size: Int, encrypts: Boolean): ByteArray {
        require(nonce.size >= NONCE) { "AES-CCM needs an 11-byte nonce" }
        val counters = ByteArray(PIECE)
        for (at in 0 until PIECE step 16) {
            counters[at] = (LENGTH_BYTES - 1).toByte()
            nonce.copyInto(counters, at + 1, 0, NONCE)
        }
        val stream = ByteArray(PIECE)
        val chain = ByteArray(PIECE)
        val part = ByteArray(16)
        val tag = ByteArray(TAG)
        aesStream(key, cbc = false).use { ecb ->
            aesStream(key, cbc = true).use { mac ->
                // Counter 0 masks the tag.
                ecb.update(counters, 0, 16, stream)
                stream.copyInto(tag, 0, 0, TAG)
                val head = macHead(nonce, aad, size)
                mac.run(head, 0, head.size, chain)
                var done = 0
                while (done < size) {
                    val count = minOf(PIECE, size - done)
                    val whole = (count + 15) and 15.inv()
                    for (at in 0 until whole step 16) counters.putCounter(at, 1 + (done + at) / 16)
                    ecb.update(counters, 0, whole, stream)
                    if (encrypts) mac.payload(data, from + done, count, part, chain)
                    for (i in 0 until count) data[from + done + i] = (data[from + done + i].toInt() xor stream[i].toInt()).toByte()
                    if (!encrypts) mac.payload(data, from + done, count, part, chain)
                    done += count
                }
                // The chain keeps its last block at the end of the last piece that went through.
                val end = if (size == 0) (head.size - 1) % PIECE + 1 else lastPiece(size)
                for (i in 0 until TAG) tag[i] = (tag[i].toInt() xor chain[end - 16 + i].toInt()).toByte()
            }
        }
        return tag
    }

    /** Where the last output of [payload] ends in its array, for a payload of [size] bytes. */
    private fun lastPiece(size: Int): Int = if (size % 16 != 0) 16 else (size - 1) % PIECE + 1

    /** The MAC over one piece of the payload. A last block that is not full is filled with zeros. */
    private fun AesStream.payload(data: ByteArray, from: Int, count: Int, part: ByteArray, chain: ByteArray) {
        val full = count and 15.inv()
        if (full > 0) update(data, from, full, chain)
        if (full == count) return
        part.fill(0)
        data.copyInto(part, 0, from + full, from + count)
        update(part, 0, 16, chain)
    }

    private fun ByteArray.putCounter(at: Int, value: Int) {
        this[at + 12] = (value ushr 24).toByte()
        this[at + 13] = (value ushr 16).toByte()
        this[at + 14] = (value ushr 8).toByte()
        this[at + 15] = value.toByte()
    }

    /** The first block of the MAC and the additional data after it, filled to whole blocks. */
    private fun macHead(nonce: ByteArray, aad: ByteArray, size: Int): ByteArray {
        val head = ByteArray(16 + if (aad.isEmpty()) 0 else ((2 + aad.size + 15) / 16) * 16)
        val flags = (if (aad.isEmpty()) 0 else 0x40) or (((TAG - 2) / 2) shl 3) or (LENGTH_BYTES - 1)
        head[0] = flags.toByte()
        nonce.copyInto(head, 1, 0, NONCE)
        head.putCounter(0, size)
        if (aad.isNotEmpty()) {
            head[16] = (aad.size ushr 8).toByte()
            head[17] = aad.size.toByte()
            aad.copyInto(head, 18)
        }
        return head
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
