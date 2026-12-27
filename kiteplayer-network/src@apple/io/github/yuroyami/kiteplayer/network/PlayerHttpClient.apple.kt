package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import io.ktor.http.Url
import io.ktor.utils.io.ByteReadChannel
import platform.Foundation.NSURLErrorNetworkConnectionLost

internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(Darwin) {
        if (proxy != null) {
            engine {
                val url = Url(proxy.address)
                // The string keys of the proxy dictionary, which iOS takes as macOS does.
                configureSession {
                    connectionProxyDictionary = mapOf<Any?, Any>(
                        "HTTPEnable" to 1,
                        "HTTPProxy" to url.host,
                        "HTTPPort" to url.port,
                        "HTTPSEnable" to 1,
                        "HTTPSProxy" to url.host,
                        "HTTPSPort" to url.port,
                    )
                }
            }
        }
        configure()
    }

// NSURLSession returns a proxy's 407 as the response. It calls no challenge handler for it and
// ignores a login in the proxy dictionary, so a proxy with credentials cannot be served (#703).
internal actual val clientSendsProxyLogin: Boolean = false

internal actual fun decodedBody(coding: String, body: ByteReadChannel): ByteReadChannel? = body

internal actual val decodedRangeIsCut: Boolean = true

// NSURLErrorNetworkConnectionLost is the server's hang-up. A closed port and an unknown host have codes of their own.
internal actual fun brokeOff(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.take(8).any { (it as? DarwinHttpRequestException)?.origin?.code == NSURLErrorNetworkConnectionLost }

internal actual val headersMayBeHidden: Boolean = false
