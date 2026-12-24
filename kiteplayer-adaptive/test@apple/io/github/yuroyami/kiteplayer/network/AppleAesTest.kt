package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertNotNull

/** On Apple the platform cipher is CommonCrypto, so the shared vector tests run through it (#866). */
class AppleAesTest {

    @Test
    fun commonCryptoAnswersBothWays() {
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16) { (15 - it).toByte() }
        val data = ByteArray(64) { (it * 7).toByte() }
        assertNotNull(platformAesCbcEncrypt(data, key, iv), "CommonCrypto did not encrypt")
        assertNotNull(platformAesCbcDecrypt(data, key, iv), "CommonCrypto did not decrypt")
        assertNotNull(platformAesCtr(data, key, iv), "CommonCrypto did not count")
    }
}
