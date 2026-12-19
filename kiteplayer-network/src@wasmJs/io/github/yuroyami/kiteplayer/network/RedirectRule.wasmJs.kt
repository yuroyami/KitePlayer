@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.network

import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import kotlin.js.JsAny

// Node hands the redirect to Ktor, which raises the event a RedirectRule checks. A browser hands
// back a redirect with no status and no address, which RedirectRule.refuseHidden refuses.
internal actual fun HttpRequestBuilder.keepRedirectsVisible() {
    fetchOptions { redirect = "manual".toJsString() }
}

// A browser follows a redirect inside fetch, and Ktor's response keeps the address it asked for. The
// request is marked, and the fetch wrapper adds the address that answered as a header.
internal actual fun HttpRequestBuilder.askWhereItLands() {
    installLandingFetch()
    fetchOptions { markLanding(this) }
}

internal actual fun landedAt(response: HttpResponse): String =
    response.headers[LANDED_HEADER] ?: response.call.request.url.toString()

@JsFun("(init) => { init.kiteLanding = true; }")
private external fun markLanding(init: JsAny)

/**
 * Wraps the global fetch once. A response to a marked request that a redirect moved is handed on
 * with the address that answered in [LANDED_HEADER]. Every other response is handed on as it came,
 * so the page's own fetch calls see no change.
 */
@JsFun(
    """() => {
      if (globalThis.__kiteLandingFetch === true || typeof globalThis.fetch !== 'function') return;
      const original = globalThis.fetch;
      globalThis.fetch = function (input, init) {
        const marked = init != null && init.kiteLanding === true;
        return original.call(this, input, init).then((answer) => {
          if (!marked || !answer.redirected || answer.type === 'opaqueredirect') return answer;
          const headers = new Headers(answer.headers);
          headers.set('x-kite-landed', answer.url);
          return new Response(answer.body, { status: answer.status, statusText: answer.statusText, headers });
        });
      };
      globalThis.__kiteLandingFetch = true;
    }""",
)
private external fun installLandingFetch()
