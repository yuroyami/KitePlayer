@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.http.Url
import io.ktor.util.GZipEncoder
import io.ktor.utils.io.ByteReadChannel
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.io.EOFException
import java.net.ConnectException
import java.net.Proxy
import java.net.SocketException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(OkHttp) {
        if (proxy != null) {
            engine {
                if (!proxy.isSocks) this.proxy = ProxyBuilder.http(Url(proxy.address))
                config {
                    if (proxy.isSocks) {
                        // Java's own SOCKS client asks one login of the whole process and falls back to the name of the user (#1577).
                        val _ = proxy(Proxy.NO_PROXY).socketFactory(SocksSocketFactory(proxy))
                        if (proxy.looksUpNames) { val _ = dns(NamesForTheProxy) }
                    } else {
                        proxy.username?.let { proxyAuthenticator(ProxyLogin(it, proxy.password.orEmpty())) }
                    }
                    proxyClientTuning?.invoke(this)
                }
            }
        }
        configure()
    }

internal actual val clientSendsProxyLogin: Boolean = true

/**
 * A change that a test makes to each OkHttp client with a proxy, such as trust in its own TLS
 * server, or null. Only tests set it.
 */
internal var proxyClientTuning: (OkHttpClient.Builder.() -> Unit)? = null

/** Answers a 407 of the proxy with a Basic login, once for each request (#703). */
private class ProxyLogin(private val username: String, private val password: String) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        // OkHttp asks once before it opens a tunnel, with a challenge of its own; only a real 407 is answered.
        if (response.challenges().none { it.scheme.equals("Basic", ignoreCase = true) }) return null
        // The proxy refused these credentials already, so a second try would loop.
        if (response.request.header(PROXY_AUTHORIZATION) != null) return null
        return response.request.newBuilder()
            .header(PROXY_AUTHORIZATION, Credentials.basic(username, password, Charsets.UTF_8))
            .build()
    }

    private companion object {
        const val PROXY_AUTHORIZATION = "Proxy-Authorization"
    }
}

internal actual fun decodedBody(coding: String, body: ByteReadChannel): ByteReadChannel? =
    if (coding == "gzip" || coding == "x-gzip") GZipEncoder.decode(body) else null

internal actual val decodedRangeIsCut: Boolean = false

// OkHttp gives the end of the connection as an EOFException inside its own, and a reset as the socket's
// failure. A handshake that broke off is left out: it can be the server's answer to an old protocol.
internal actual fun brokeOff(failure: Throwable): Boolean {
    val chain = generateSequence(failure) { it.cause }.take(8).toList()
    if (chain.any { it is SSLException || it is ConnectException }) return false
    return chain.any { it is EOFException || (it is SocketException && it.message?.contains("reset", ignoreCase = true) == true) }
}

internal actual val headersMayBeHidden: Boolean = false

// OkHttp throws the exceptions of Java, which the core knows. For a host with several addresses it throws the failure
// of the first and keeps those of the others beside it, and a certificate that is not trusted says more than an
// address where nothing answers.
internal actual fun engineFailureReason(failure: Throwable): SourceFailureReason? {
    fun causes(of: Throwable) = generateSequence(of) { it.cause }.take(8)
    val beside = causes(failure).flatMap { it.suppressed.asSequence() }.flatMap(::causes)
    return SourceFailureReason.CertificateNotTrusted.takeIf { beside.any { it is CertificateException || it is SSLPeerUnverifiedException } }
}

internal actual suspend fun browserRefusal(uri: String): BrowserRefusal? = null
