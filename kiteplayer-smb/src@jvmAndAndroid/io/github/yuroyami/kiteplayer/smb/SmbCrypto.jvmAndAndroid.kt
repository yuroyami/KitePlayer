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

internal actual fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
    Cipher.getInstance("AES/CBC/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(data)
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

    override fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray? =
        try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce, 0, 12))
                updateAAD(aad)
                doFinal(sealed)
            }
        } catch (_: AEADBadTagException) {
            null
        }
}
