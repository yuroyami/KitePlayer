package io.github.yuroyami.kiteplayer.srt

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// PBKDF2 of RFC 8018 over the bytes themselves. The platform's own PBKDF2 takes characters and encodes
// them again, so a passphrase with a letter outside ASCII gave another key than SRT's (#1484).
internal actual fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(password, "HmacSHA1")) }
    val key = ByteArray(keyLength)
    var filled = 0
    var block = 1
    while (filled < keyLength) {
        mac.update(salt)
        var turn = mac.doFinal(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
        val sum = turn.copyOf()
        repeat(iterations - 1) {
            turn = mac.doFinal(turn)
            for (i in sum.indices) sum[i] = (sum[i].toInt() xor turn[i].toInt()).toByte()
        }
        val count = minOf(sum.size, keyLength - filled)
        sum.copyInto(key, filled, 0, count)
        filled += count
        block++
    }
    return key
}

// RFC 3394 over single AES blocks. Android has no "AESWrap" cipher in every release, and ECB
// without padding is there in all of them.
private val DEFAULT_IV = ByteArray(8) { 0xA6.toByte() }

internal actual fun aesKeyWrap(kek: ByteArray, key: ByteArray): ByteArray {
    require(key.size % 8 == 0 && key.size >= 16) { "A wrapped key is a multiple of 8 bytes" }
    val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES")) }
    val n = key.size / 8
    val a = DEFAULT_IV.copyOf()
    val r = key.copyOf()
    val block = ByteArray(16)
    for (j in 0 until 6) {
        for (i in 1..n) {
            a.copyInto(block, 0)
            r.copyInto(block, 8, (i - 1) * 8, i * 8)
            val b = cipher.doFinal(block)
            val t = (n * j + i).toLong()
            for (k in 0 until 8) a[k] = (b[k].toInt() xor (t ushr (56 - 8 * k)).toInt()).toByte()
            b.copyInto(r, (i - 1) * 8, 8, 16)
        }
    }
    return a + r
}

internal actual fun aesKeyUnwrap(kek: ByteArray, wrapped: ByteArray): ByteArray? {
    if (wrapped.size % 8 != 0 || wrapped.size < 24) return null
    val cipher = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES")) }
    val n = wrapped.size / 8 - 1
    val a = wrapped.copyOfRange(0, 8)
    val r = wrapped.copyOfRange(8, wrapped.size)
    val block = ByteArray(16)
    for (j in 5 downTo 0) {
        for (i in n downTo 1) {
            val t = (n * j + i).toLong()
            for (k in 0 until 8) block[k] = (a[k].toInt() xor (t ushr (56 - 8 * k)).toInt()).toByte()
            r.copyInto(block, 8, (i - 1) * 8, i * 8)
            val b = cipher.doFinal(block)
            b.copyInto(a, 0, 0, 8)
            b.copyInto(r, (i - 1) * 8, 8, 16)
        }
    }
    return if (a.contentEquals(DEFAULT_IV)) r else null
}

private val random = SecureRandom()

internal actual fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

internal actual fun aesCtr(key: ByteArray): CtrCipher = object : CtrCipher {
    private val cipher = Cipher.getInstance("AES/CTR/NoPadding")
    private val spec = SecretKeySpec(key, "AES")

    override fun apply(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        cipher.init(Cipher.ENCRYPT_MODE, spec, IvParameterSpec(iv))
        val _ = cipher.doFinal(data, offset, length, data, offset)
    }
}
