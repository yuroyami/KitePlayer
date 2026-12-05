package io.github.yuroyami.kiteplayer.srt

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// The passphrase is ASCII in practice. PBEKeySpec takes characters, and an ASCII character
// encodes to the same byte under every provider.
internal actual fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
    val chars = CharArray(password.size) { (password[it].toInt() and 0xFF).toChar() }
    val spec = PBEKeySpec(chars, salt, iterations, keyLength * 8)
    return try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
    } finally {
        spec.clearPassword()
    }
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
