@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package io.github.yuroyami.kiteplayer.network

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.alloc
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCOperation
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCSuccess
import platform.posix.size_tVar

/** Apple's CommonCrypto, which runs on the processor's AES instructions (#866). */
internal actual fun platformAesCbcDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? =
    commonCryptoCbc(kCCDecrypt, data, key, iv)

/** CommonCrypto the other way, for a segment the variant switch wrote again (#866). */
internal actual fun platformAesCbcEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? =
    commonCryptoCbc(kCCEncrypt, data, key, iv)

/** Whole blocks through AES-128-CBC with no padding (options 0), or null when CommonCrypto refuses. */
private fun commonCryptoCbc(operation: CCOperation, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? {
    if (data.isEmpty()) return ByteArray(0)
    val out = ByteArray(data.size)
    val done = memScoped {
        val moved = alloc<size_tVar>()
        val status = data.usePinned { input ->
            out.usePinned { output ->
                key.usePinned { k ->
                    iv.usePinned { v ->
                        CCCrypt(
                            operation, kCCAlgorithmAES, 0u,
                            k.addressOf(0), key.size.convert(), v.addressOf(0),
                            input.addressOf(0), data.size.convert(),
                            output.addressOf(0), out.size.convert(), moved.ptr,
                        )
                    }
                }
            }
        }
        status == kCCSuccess && moved.value.toLong() == data.size.toLong()
    }
    return if (done) out else null
}
