package io.github.yuroyami.kiteplayer.srt

/** PBKDF2 with HMAC-SHA1, from the platform's crypto library. */
internal expect fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray

/** AES key wrap of RFC 3394 with its default initial value. */
internal expect fun aesKeyWrap(kek: ByteArray, key: ByteArray): ByteArray

/** The reverse of [aesKeyWrap], or null when the integrity check fails, which means a wrong passphrase. */
internal expect fun aesKeyUnwrap(kek: ByteArray, wrapped: ByteArray): ByteArray?

/** [count] bytes from the platform's secure random source. */
internal expect fun secureRandomBytes(count: Int): ByteArray

/** AES in counter mode for one key. */
internal expect fun aesCtr(key: ByteArray): CtrCipher

internal interface CtrCipher {
    /** Encrypts or decrypts [length] bytes of [data] from [offset] in place, starting from the 16-byte [iv]. */
    fun apply(iv: ByteArray, data: ByteArray, offset: Int, length: Int)
}
