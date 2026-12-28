package io.github.yuroyami.kiteplayer.ffmpeg

// KitePlayer has no sockets of its own in a native Windows build. A desktop app runs on the JVM.

internal actual fun connectWire(host: String, port: Int): Wire = noSockets()
internal actual fun listenOnThisDevice(): WireListener = noSockets()
internal actual fun addressOf(host: String): ByteArray = noSockets()

private fun noSockets(): Nothing = throw WireFailure("a native Windows build cannot carry a stream through a SOCKS proxy")
