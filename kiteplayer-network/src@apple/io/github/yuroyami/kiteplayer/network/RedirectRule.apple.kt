package io.github.yuroyami.kiteplayer.network

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse

// The Darwin engine leaves every redirect to Ktor, which raises the event a RedirectRule checks.
internal actual fun HttpRequestBuilder.keepRedirectsVisible() = Unit

internal actual fun HttpRequestBuilder.askWhereItLands() = Unit

internal actual fun landedAt(response: HttpResponse): String = response.call.request.url.toString()
