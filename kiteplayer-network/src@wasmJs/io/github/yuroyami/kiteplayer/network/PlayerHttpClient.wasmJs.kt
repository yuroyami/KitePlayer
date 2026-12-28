@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.js.Js
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.await
import kotlin.js.JsString
import kotlin.js.Promise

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

internal actual suspend fun browserRefusal(uri: String): BrowserRefusal? = browserRefusalOf(askWhetherTheServerWorks(uri).await<JsString>().toString())

/**
 * Asks the server of an address in the form that any page may send. The answer shows nothing of the file, and that it
 * comes at all says that the server works. A closed port or a dead server fails here too, and gives an empty text.
 */
@JsFun(
    """(address) => {
      const page = globalThis.origin || (globalThis.location && globalThis.location.origin);
      if (!page || page === 'null' || typeof fetch !== 'function') return Promise.resolve('');
      let url;
      try { url = new URL(address, page); } catch (e) { return Promise.resolve(''); }
      if ((url.protocol !== 'http:' && url.protocol !== 'https:') || url.origin === page) return Promise.resolve('');
      const host = url.hostname;
      const own = host === 'localhost' || host.endsWith('.localhost') || host.startsWith('127.') || host === '[::1]';
      if (url.protocol === 'http:' && page.startsWith('https:') && !own) return Promise.resolve('insecure ' + page);
      const limit = new AbortController();
      const timer = setTimeout(() => limit.abort(), 5000);
      return fetch(url.href, { method: 'HEAD', mode: 'no-cors', cache: 'no-store', credentials: 'omit', signal: limit.signal })
        .then(() => 'refused ' + page, () => '')
        .finally(() => clearTimeout(timer));
    }""",
)
private external fun askWhetherTheServerWorks(address: String): Promise<JsString>
