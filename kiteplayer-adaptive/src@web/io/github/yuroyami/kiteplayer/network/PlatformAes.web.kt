package io.github.yuroyami.kiteplayer.network

/** The browser's cipher answers only asynchronously, and the reader needs the bytes now, so the Kotlin one runs (#866). */
internal actual fun platformAesCbcDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = null

/** The browser's cipher answers only asynchronously, so the Kotlin one runs here too (#866). */
internal actual fun platformAesCbcEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray? = null

/** The browser's cipher answers only asynchronously, so the Kotlin one runs here too. */
internal actual fun platformAesCtr(data: ByteArray, key: ByteArray, counter: ByteArray): ByteArray? = null
