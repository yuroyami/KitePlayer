@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.time.Duration

// A web page has no sockets.

@KitePlayerInternalApi
public actual fun openTcp(host: String, port: Int, timeout: Duration, active: () -> Boolean): Connection = noSockets()

@KitePlayerInternalApi
public actual fun hostAddresses(host: String): List<String> = noSockets()

@KitePlayerInternalApi
public actual fun openUdp(host: String, port: Int, receiveBufferBytes: Int): Connection = noSockets()

@KitePlayerInternalApi
public actual fun listenUdp(port: Int, receiveBufferBytes: Int, bindHost: String?): Connection = noSockets()

private fun noSockets(): Nothing = throw UnsupportedOperationException("A web page has no TCP or UDP sockets")
