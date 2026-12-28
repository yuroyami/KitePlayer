package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.NetworkStatus
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.utils.io.ByteReadChannel

/**
 * Native Linux, Windows and Android native have no HTTP engine here: TLS comes from the operating
 * system through the engine, and these platforms have none to delegate to. So no client can be
 * made, and a network item fails when it opens.
 */
internal actual fun playerHttpClient(proxy: NetworkProxy?, configure: HttpClientConfig<*>.() -> Unit): HttpClient =
    throw UnsupportedOperationException("kiteplayer-network has no HTTP engine on this platform")

internal actual val clientSendsProxyLogin: Boolean = false

internal actual fun HttpRequestBuilder.keepRedirectsVisible() = Unit

internal actual fun platformStoreFiles(): StoreFiles? = null

internal actual fun platformNetworkStatus(): NetworkStatus? = null

internal actual fun HttpRequestBuilder.askWhereItLands() = Unit

internal actual fun landedAt(response: HttpResponse): String = response.call.request.url.toString()

internal actual fun decodedBody(coding: String, body: ByteReadChannel): ByteReadChannel? = body

internal actual val decodedRangeIsCut: Boolean = false

internal actual fun brokeOff(failure: Throwable): Boolean = false

internal actual val headersMayBeHidden: Boolean = false

internal actual fun engineFailureReason(failure: Throwable): SourceFailureReason? = null

internal actual fun platformDownloadConditions(): DownloadConditions = DownloadConditions()

internal actual suspend fun browserRefusal(uri: String): BrowserRefusal? = null
