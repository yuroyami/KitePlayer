package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.mp4.Fmp4Decrypt
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * The ciphers of this module for [Fmp4Decrypt], which takes Common Encryption off MP4 fragments.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public object CommonEncryptionCiphers : Fmp4Decrypt.Ciphers {
    override fun ctr(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray = Aes128Ctr.crypt(data, key, counter)

    override fun cbc(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray = Aes128Cbc.decrypt(data, key, iv, padded = false)
}
