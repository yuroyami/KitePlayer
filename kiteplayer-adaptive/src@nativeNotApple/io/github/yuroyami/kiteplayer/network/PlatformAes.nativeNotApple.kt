package io.github.yuroyami.kiteplayer.network

/** No platform cipher is reached from here yet, so the Kotlin one runs (#866). */
internal actual fun platformAesCbcDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = null

/** No platform cipher is reached from here yet, so the Kotlin one runs (#866). */
internal actual fun platformAesCbcEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = null

/** No platform cipher is reached from here yet, so the Kotlin one runs. */
internal actual fun platformAesCtr(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray? = null
