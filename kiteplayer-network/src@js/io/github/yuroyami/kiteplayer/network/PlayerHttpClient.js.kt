package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.js.Js
import io.ktor.utils.io.ByteReadChannel

// The browser makes every connection and applies its own proxy settings, so the proxy changes nothing here.
internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(Js) { configure() }

internal actual val clientSendsProxyLogin: Boolean = false

internal actual fun decodedBody(coding: String, body: ByteReadChannel): ByteReadChannel? = body

internal actual val decodedRangeIsCut: Boolean = false

internal actual fun brokeOff(failure: Throwable): Boolean = false

// Node shows every header.
internal actual val headersMayBeHidden: Boolean = notInNode()

private fun notInNode(): Boolean = js("typeof process === 'undefined' || !process.versions || !process.versions.node")

// A browser says only that the request failed, whatever the cause.
internal actual fun engineFailureReason(failure: Throwable): SourceFailureReason? = null
