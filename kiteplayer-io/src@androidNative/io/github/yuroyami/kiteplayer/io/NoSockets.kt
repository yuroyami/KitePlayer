@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.time.Duration

// KitePlayer has no sockets on Android native. An Android app reads through the JVM ones.

@KitePlayerInternalApi
public actual fun openTcp(host: String, port: Int, timeout: Duration, active: () -> Boolean): Connection = noSockets()

@KitePlayerInternalApi
public actual fun hostAddresses(host: String): List<String> = noSockets()

@KitePlayerInternalApi
public actual fun openUdp(host: String, port: Int, receiveBufferBytes: Int): Connection = noSockets()

@KitePlayerInternalApi
public actual fun listenUdp(port: Int, receiveBufferBytes: Int, bindHost: String?): Connection = noSockets()

private fun noSockets(): Nothing = throw UnsupportedOperationException("KitePlayer has no TCP or UDP sockets on Android native")
