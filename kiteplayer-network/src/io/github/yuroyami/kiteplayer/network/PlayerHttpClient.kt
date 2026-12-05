package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/**
 * A client on this platform's own engine, named rather than found: OkHttp on Android and the JVM,
 * NSURLSession through Darwin on Apple, and the browser's fetch on the web.
 *
 * `HttpClient()` with no engine takes the first one on the classpath, so an app that also brings
 * CIO, the Android engine or the Java one for its own calls could move the player onto it, and
 * [RedirectRule] on the JVM and Android relies on OkHttp leaving every redirect to Ktor (#925). An
 * app that wants another engine passes its own client.
 *
 * With a [proxy], OkHttp and Darwin send every request through it, the tunnels of https included
 * (#703). OkHttp answers the proxy's 407 with the proxy's credentials. The browser makes its own
 * connections, so the web client ignores the proxy.
 */
internal expect fun playerHttpClient(proxy: NetworkProxy? = null, configure: HttpClientConfig<*>.() -> Unit = {}): HttpClient

/**
 * Whether [playerHttpClient] answers a proxy's 407 with [NetworkProxy.username] and
 * [NetworkProxy.password]. Darwin does not: NSURLSession hands the 407 back as the response and
 * never asks for the login. Where this is false, a proxy with credentials fails closed (#703).
 */
internal expect val clientSendsProxyLogin: Boolean
