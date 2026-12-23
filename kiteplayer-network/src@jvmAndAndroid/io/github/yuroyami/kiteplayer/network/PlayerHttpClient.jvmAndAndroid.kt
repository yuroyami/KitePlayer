package io.github.yuroyami.kiteplayer.network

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

internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    HttpClient(OkHttp) {
        if (proxy != null) {
            engine {
                this.proxy = ProxyBuilder.http(Url(proxy.address))
                config {
                    proxy.username?.let { proxyAuthenticator(ProxyLogin(it, proxy.password.orEmpty())) }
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
