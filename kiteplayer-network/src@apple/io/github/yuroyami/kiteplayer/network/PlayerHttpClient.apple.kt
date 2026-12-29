// An error code has 32 bits on one watch platform, so each is compared as a Long.
@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class, kotlinx.cinterop.UnsafeNumber::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinHttpRequestException
import io.ktor.http.Url
import io.ktor.utils.io.ByteReadChannel
import platform.Foundation.NSURLAuthenticationMethodDefault
import platform.Foundation.NSURLAuthenticationMethodHTTPBasic
import platform.Foundation.NSURLAuthenticationMethodHTTPDigest
import platform.Foundation.NSURLErrorCannotConnectToHost
import platform.Foundation.NSURLErrorCannotFindHost
import platform.Foundation.NSURLErrorClientCertificateRequired
import platform.Foundation.NSURLErrorDNSLookupFailed
import platform.Foundation.NSURLErrorDataNotAllowed
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorInternationalRoamingOff
import platform.Foundation.NSURLErrorNetworkConnectionLost
import platform.Foundation.NSURLErrorNotConnectedToInternet
import platform.Foundation.NSURLErrorSecureConnectionFailed
import platform.Foundation.NSURLErrorServerCertificateHasBadDate
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeRejectProtectionSpace
import platform.Foundation.authenticationMethod

internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(Darwin) {
        engine {
            val proxyUrl = proxy?.takeUnless { it.isSocks }?.let { Url(it.address) }
            // The player answers a login itself (#1562). NSURLSession sent each refused request a second time.
            handleChallenge { _, _, challenge, answer ->
                val asksForALogin = challenge.protectionSpace.authenticationMethod in LOGIN_METHODS
                answer(if (asksForALogin) NSURLSessionAuthChallengeRejectProtectionSpace else NSURLSessionAuthChallengePerformDefaultHandling, null)
            }
            configureSession {
                // The system's store would keep films on the device, and could answer a request for the whole
                // file with the part it kept of the request before (#1916). The segment store is the player's own.
                URLCache = null
                URLCredentialStorage = null
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
                // NSURLSession hands the names of servers to a SOCKS proxy (#1577), as `socks5h` asks and `socks5` allows.
                if (proxy != null && proxy.isSocks) {
                    connectionProxyDictionary = mapOf<Any?, Any>(
                        "SOCKSEnable" to 1,
                        "SOCKSProxy" to proxy.host.removeSurrounding("[", "]"),
                        "SOCKSPort" to proxy.port,
                    )
                }
                // The string keys of the proxy dictionary, which iOS takes as macOS does.
                if (proxyUrl != null) {
                    connectionProxyDictionary = mapOf<Any?, Any>(
                        "HTTPEnable" to 1,
                        "HTTPProxy" to proxyUrl.host,
                        "HTTPPort" to proxyUrl.port,
                        "HTTPSEnable" to 1,
                        "HTTPSProxy" to proxyUrl.host,
                        "HTTPSPort" to proxyUrl.port,
                    )
                }
            }
        }
        configure()
    }

private val LOGIN_METHODS = listOf(NSURLAuthenticationMethodDefault, NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest)

// NSURLSession returns a proxy's 407 as the response. It calls no challenge handler for it and
// ignores a login in the proxy dictionary, so a proxy with credentials cannot be served (#703).
internal actual val clientSendsProxyLogin: Boolean = false

internal actual fun decodedBody(coding: String, body: ByteReadChannel): ByteReadChannel? = body

internal actual val decodedRangeIsCut: Boolean = true

// NSURLErrorNetworkConnectionLost is the server's hang-up. A closed port and an unknown host have codes of their own.
internal actual fun brokeOff(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.take(8).any { (it as? DarwinHttpRequestException)?.origin?.code?.toLong() == NSURLErrorNetworkConnectionLost.toLong() }

internal actual val headersMayBeHidden: Boolean = false

internal actual fun engineFailureReason(failure: Throwable): SourceFailureReason? {
    val error = generateSequence(failure) { it.cause }.take(8).firstNotNullOfOrNull { (it as? DarwinHttpRequestException)?.origin } ?: return null
    if (error.domain != NSURLErrorDomain) return null
    return when (error.code.toLong()) {
        NSURLErrorNotConnectedToInternet.toLong(), NSURLErrorDataNotAllowed.toLong(), NSURLErrorInternationalRoamingOff.toLong() -> SourceFailureReason.NoNetwork
        NSURLErrorCannotFindHost.toLong(), NSURLErrorDNSLookupFailed.toLong() -> SourceFailureReason.UnknownHost
        // A bad network can break a secure connection while it is made, with a code of its own.
        NSURLErrorCannotConnectToHost.toLong(), NSURLErrorNetworkConnectionLost.toLong(), NSURLErrorSecureConnectionFailed.toLong() -> SourceFailureReason.NoAnswer
        // From a certificate with a wrong date to a certificate of the client that the server asks for.
        in NSURLErrorClientCertificateRequired.toLong()..NSURLErrorServerCertificateHasBadDate.toLong() -> SourceFailureReason.CertificateNotTrusted
        else -> null
    }
}

internal actual suspend fun browserRefusal(uri: String): BrowserRefusal? = null
