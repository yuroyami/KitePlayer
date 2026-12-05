@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.srt

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCryptorCreateWithMode
import platform.CoreCrypto.CCCryptorRefVar
import platform.CoreCrypto.CCCryptorRelease
import platform.CoreCrypto.CCCryptorUpdate
import platform.CoreCrypto.CCKeyDerivationPBKDF
import platform.CoreCrypto.CCSymmetricKeyUnwrap
import platform.CoreCrypto.CCSymmetricKeyWrap
import platform.CoreCrypto.CCrfc3394_iv
import platform.CoreCrypto.CCrfc3394_ivLen
import platform.CoreCrypto.ccNoPadding
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCModeCTR
import platform.CoreCrypto.kCCModeOptionCTR_BE
import platform.CoreCrypto.kCCPBKDF2
import platform.CoreCrypto.kCCPRFHmacAlgSHA1
import platform.CoreCrypto.kCCSuccess
import platform.CoreCrypto.kCCWRAPAES
import platform.posix.arc4random_buf
import platform.posix.size_tVar

// The passphrase arrives as the UTF-8 bytes of a Kotlin string, so it decodes back exactly.
internal actual fun pbkdf2HmacSha1(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
    val out = ByteArray(keyLength)
    val status = CCKeyDerivationPBKDF(
        kCCPBKDF2, password.decodeToString(), password.size.convert(),
        salt.asUByteArray().refTo(0), salt.size.convert(),
        kCCPRFHmacAlgSHA1, iterations.convert(),
        out.asUByteArray().refTo(0), out.size.convert(),
    )
    check(status == kCCSuccess) { "PBKDF2 failed with CommonCrypto status $status" }
    return out
}

internal actual fun aesKeyWrap(kek: ByteArray, key: ByteArray): ByteArray = memScoped {
    val out = ByteArray(key.size + 8)
    val length = alloc<size_tVar>().apply { value = out.size.convert() }
    val status = CCSymmetricKeyWrap(
        kCCWRAPAES, CCrfc3394_iv, CCrfc3394_ivLen,
        kek.asUByteArray().refTo(0), kek.size.convert(),
        key.asUByteArray().refTo(0), key.size.convert(),
        out.asUByteArray().refTo(0), length.ptr,
    )
    check(status == kCCSuccess) { "AES key wrap failed with CommonCrypto status $status" }
    out.copyOf(length.value.toInt())
}

internal actual fun aesKeyUnwrap(kek: ByteArray, wrapped: ByteArray): ByteArray? = memScoped {
    if (wrapped.size % 8 != 0 || wrapped.size < 24) return@memScoped null
    val out = ByteArray(wrapped.size - 8)
    val length = alloc<size_tVar>().apply { value = out.size.convert() }
    val status = CCSymmetricKeyUnwrap(
        kCCWRAPAES, CCrfc3394_iv, CCrfc3394_ivLen,
        kek.asUByteArray().refTo(0), kek.size.convert(),
        wrapped.asUByteArray().refTo(0), wrapped.size.convert(),
        out.asUByteArray().refTo(0), length.ptr,
    )
    if (status != kCCSuccess) null else out.copyOf(length.value.toInt())
}

internal actual fun secureRandomBytes(count: Int): ByteArray {
    val out = ByteArray(count)
    if (count > 0) arc4random_buf(out.refTo(0), count.convert())
    return out
}

internal actual fun aesCtr(key: ByteArray): CtrCipher = object : CtrCipher {
    // CommonCrypto keeps the counter inside the cryptor, so each packet gets a new one.
    override fun apply(iv: ByteArray, data: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        memScoped {
            val ref = alloc<CCCryptorRefVar>()
            val created = CCCryptorCreateWithMode(
                kCCEncrypt, kCCModeCTR, kCCAlgorithmAES, ccNoPadding,
                iv.refTo(0), key.refTo(0), key.size.convert(),
                null, 0.convert(), 0, kCCModeOptionCTR_BE, ref.ptr,
            )
            check(created == kCCSuccess) { "AES-CTR setup failed with CommonCrypto status $created" }
            try {
                val moved = alloc<size_tVar>()
                val status = CCCryptorUpdate(ref.value, data.refTo(offset), length.convert(), data.refTo(offset), length.convert(), moved.ptr)
                check(status == kCCSuccess) { "AES-CTR failed with CommonCrypto status $status" }
            } finally {
                CCCryptorRelease(ref.value)
            }
        }
    }
}
