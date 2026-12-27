package io.github.yuroyami.kiteplayer.internal

/** The browser has no filesystem path to read; the caller warns typed. */
internal actual fun readExternalFile(path: String, limit: FileLimit): ExternalFile = ExternalFile.Unreadable

internal actual fun readExternalRange(path: String, from: Long, length: Int): ByteArray? = null

internal actual val playerPlatformName: String = "wasm"

/** The browser's own description of itself, or Node's. A page has nothing better to go by. */
internal actual fun playerSystemDescription(): String = systemDescription()

@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun systemDescription(): String = js(
    "typeof navigator !== 'undefined' && navigator.userAgent ? navigator.userAgent : typeof process !== 'undefined' ? process.platform + ' ' + process.arch + ', Node ' + process.version : 'unknown'",
)
