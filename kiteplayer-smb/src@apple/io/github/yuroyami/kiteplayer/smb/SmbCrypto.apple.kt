@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.smb

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.refTo
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCHmacAlgorithm
import platform.CoreCrypto.CCHmacContext
import platform.CoreCrypto.CCHmacFinal
import platform.CoreCrypto.CCHmacInit
import platform.CoreCrypto.CCHmacUpdate
import platform.CoreCrypto.CC_SHA512_CTX
import platform.CoreCrypto.CC_SHA512_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA512_Final
import platform.CoreCrypto.CC_SHA512_Init
import platform.CoreCrypto.CC_SHA512_Update
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCHmacAlgMD5
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCSuccess
import platform.posix.arc4random_buf
import platform.posix.size_tVar

internal actual fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray = hmac(kCCHmacAlgSHA256, 32, key, parts)

internal actual fun hmacMd5(key: ByteArray, vararg parts: ByteArray): ByteArray = hmac(kCCHmacAlgMD5, 16, key, parts)

private fun hmac(algorithm: CCHmacAlgorithm, size: Int, key: ByteArray, parts: Array<out ByteArray>): ByteArray = memScoped {
    val context = alloc<CCHmacContext>()
    key.usePinned { pinned ->
        CCHmacInit(context.ptr, algorithm, if (key.isEmpty()) null else pinned.addressOf(0), key.size.convert())
    }
    for (part in parts) {
        if (part.isEmpty()) continue
        part.usePinned { pinned -> CCHmacUpdate(context.ptr, pinned.addressOf(0), part.size.convert()) }
    }
    val out = ByteArray(size)
    out.usePinned { pinned -> CCHmacFinal(context.ptr, pinned.addressOf(0)) }
    out
}

internal actual fun sha512(vararg parts: ByteArray): ByteArray = memScoped {
    val context = alloc<CC_SHA512_CTX>()
    CC_SHA512_Init(context.ptr)
    for (part in parts) {
        if (part.isEmpty()) continue
        part.usePinned { pinned -> CC_SHA512_Update(context.ptr, pinned.addressOf(0), part.size.convert()) }
    }
    val out = UByteArray(CC_SHA512_DIGEST_LENGTH)
    out.usePinned { pinned -> CC_SHA512_Final(pinned.addressOf(0), context.ptr) }
    out.asByteArray()
}

internal actual fun aesEcbEncrypt(key: ByteArray, data: ByteArray): ByteArray = aes(key, null, data, ECB_MODE)

internal actual fun aesCbcEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = aes(key, iv, data, 0u)

// kCCOptionECBMode. Leaving kCCOptionPKCS7Padding out is what asks for no padding.
private const val ECB_MODE: UInt = 2u

private fun aes(key: ByteArray, iv: ByteArray?, data: ByteArray, options: UInt): ByteArray = memScoped {
    if (data.isEmpty()) return@memScoped ByteArray(0)
    val out = ByteArray(data.size)
    val moved = alloc<size_tVar>()
    val status = CCCrypt(
        kCCEncrypt, kCCAlgorithmAES, options,
        key.refTo(0), key.size.convert(),
        iv?.refTo(0),
        data.refTo(0), data.size.convert(),
        out.refTo(0), out.size.convert(), moved.ptr,
    )
    check(status == kCCSuccess) { "AES failed with CommonCrypto status $status" }
    out
}

internal actual fun secureRandomBytes(count: Int): ByteArray {
    val out = ByteArray(count)
    if (count > 0) arc4random_buf(out.refTo(0), count.convert())
    return out
}

// CommonCrypto has no GCM in its public headers, so Apple platforms offer CCM only.
internal actual val platformGcm: AeadCipher? = null
