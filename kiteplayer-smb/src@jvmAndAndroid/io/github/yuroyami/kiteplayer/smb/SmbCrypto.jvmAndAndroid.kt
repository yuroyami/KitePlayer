package io.github.yuroyami.kiteplayer.smb

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal actual fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray = hmac("HmacSHA256", key, parts)

internal actual fun hmacSha256(key: ByteArray, head: ByteArray, body: ByteArray, from: Int, to: Int): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        update(head)
        update(body, from, to - from)
        doFinal()
    }

internal actual fun hmacMd5(key: ByteArray, vararg parts: ByteArray): ByteArray = hmac("HmacMD5", key, parts)

private fun hmac(algorithm: String, key: ByteArray, parts: Array<out ByteArray>): ByteArray {
    val mac = Mac.getInstance(algorithm)
    mac.init(SecretKeySpec(key, algorithm))
    parts.forEach(mac::update)
    return mac.doFinal()
}

internal actual fun sha512(vararg parts: ByteArray): ByteArray {
    val digest = MessageDigest.getInstance("SHA-512")
    parts.forEach(digest::update)
    return digest.digest()
}

internal actual fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray =
    Cipher.getInstance("AES/ECB/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        doFinal(data)
    }

internal actual fun aesStream(key: ByteArray, cbc: Boolean): AesStream = object : AesStream {
    private val cipher = Cipher.getInstance(if (cbc) "AES/CBC/NoPadding" else "AES/ECB/NoPadding").apply {
        val spec = SecretKeySpec(key, "AES")
        if (cbc) init(Cipher.ENCRYPT_MODE, spec, IvParameterSpec(ByteArray(16))) else init(Cipher.ENCRYPT_MODE, spec)
    }

    override fun update(data: ByteArray, from: Int, count: Int, into: ByteArray) {
        val done = cipher.update(data, from, count, into, 0)
        check(done == count) { "AES gave $done bytes for $count" }
    }

    override fun close() = Unit
}

private val random = SecureRandom()

internal actual fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

internal actual val platformGcm: AeadCipher? = object : AeadCipher {
    override fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce, 0, 12))
            updateAAD(aad)
            doFinal(plain)
        }

    override fun openInPlace(key: ByteArray, nonce: ByteArray, aad: ByteArray, data: ByteArray, from: Int, size: Int): Boolean =
        try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce, 0, 12))
                updateAAD(aad)
                val _ = doFinal(data, from, size + 16, data, from)
            }
            true
        } catch (_: AEADBadTagException) {
            false
        }
}
