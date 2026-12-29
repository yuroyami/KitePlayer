package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.NetworkStatus
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.SendCountExceedException
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/** [status] with the words of the standard. The words a server sends beside its number are its own text. */
internal fun named(status: HttpStatusCode): String = HttpStatusCode.fromValue(status.value).toString().removeSuffix("Unknown Status Code").trim()

/**
 * This failure of a request for [shown], in words of this module, so that no sentence of the HTTP library
 * or of the platform reaches an app (#1802). The failure itself stays as the cause. What is typed already,
 * a cancellation and a refusal of [redirects] stay as they are. [retryable] says whether another try is
 * worth it, where the failure does not say otherwise.
 */
internal fun Throwable.inOwnWords(shown: String, redirects: RedirectRule?, retryable: Boolean = true): Throwable {
    // In a browser the HTTP library throws a plain Error for a fetch that failed. The errors of the runtime are types of their own.
    if (this !is Exception && this::class != Error::class) return this
    if (this is KtorMediaIoException || this is PlaybackException || this is CancellationException) return this
    // A platform with no HTTP client says so itself.
    if (this is UnsupportedOperationException || redirects?.isRefusal(this) == true) return this
    if (this is SendCountExceedException) {
        return KtorMediaIoException("cannot open $shown: it was redirected too many times", retryable = false, cause = this)
    }
    // The error reads the reason out of the causes, by the rules of the platform.
    val reason = engineFailureReason(this) ?: SourceFailureReason.NoAnswer.takeIf { this is SocketTimeoutException || this is ConnectTimeoutException }
        ?: PlaybackError.SourceUnavailable("", this).reason
    return KtorMediaIoException(
        "cannot reach the server of $shown: ${words(reason)}",
        retryable = retryable && reason != SourceFailureReason.CertificateNotTrusted,
        cause = this,
        reason = reason,
    )
}

private fun words(reason: SourceFailureReason): String = when (reason) {
    SourceFailureReason.NoNetwork -> "the device has no network"
    SourceFailureReason.UnknownHost -> "no server has that name"
    SourceFailureReason.NoAnswer -> "it did not answer"
    SourceFailureReason.CertificateNotTrusted -> "its certificate is not trusted"
    SourceFailureReason.PageNotAllowed -> "it does not allow the page to read from it"
    SourceFailureReason.InsecureAddress -> "a secure page reads no http address"
    else -> "the request failed"
}

/**
 * This failure, with [SourceFailureReason.NoNetwork] as its reason when the device has no network, because
 * a system without one says only that it does not know the host. [uri] is what was asked for: a server on
 * this very device needs no network.
 */
internal suspend fun Throwable.orNoNetwork(uri: String, failedBefore: Int = 0): Throwable {
    val failure = orRefusedByBrowser(uri, failedBefore) as? KtorMediaIoException ?: return this
    if (failure.status != null || failure.reason !in MAY_BE_THE_NETWORK || isThisDevice(uri) || !deviceIsOffline()) return failure
    return KtorMediaIoException(
        "cannot reach the server of ${shownUri(uri)}: ${words(SourceFailureReason.NoNetwork)}",
        retryable = failure.retryable,
        cause = failure,
        reason = SourceFailureReason.NoNetwork,
    )
}

/**
 * This failure, with the rule of the browser as its reason when one kept the page from [uri] (#1783). A browser says the
 * same for a server that refuses the page and for one that is switched off, so the server is asked once more in the
 * form that any page may send. The new failure is not worth another try. Outside of a browser this is the failure itself.
 * [failedBefore] counts the opens of [uri] that failed so before this one.
 */
internal suspend fun Throwable.orRefusedByBrowser(uri: String, failedBefore: Int = 0): Throwable {
    val failure = this as? KtorMediaIoException ?: return this
    if (failure.status != null || failure.reason != SourceFailureReason.Other || !failure.retryable) return this
    // A server that answered this page before most likely allows it, and only the connection broke. It can allow one
    // address and refuse another, so an address that never opens is asked about too.
    if (failedBefore < 2 && originOrNull(uri)?.let { it in answeredOrigins.value } == true) return this
    val refusal = browserRefusal(uri) ?: return this
    val host = runCatching { Url(uri).host }.getOrNull().orEmpty()
    val message = if (refusal.reason == SourceFailureReason.InsecureAddress) {
        "cannot open ${shownUri(uri)}: the page ${refusal.page} is secure, and the browser lets it read nothing from the http address of $host"
    } else {
        "cannot open ${shownUri(uri)}: the server $host works and does not allow the page ${refusal.page} to read from it (CORS)"
    }
    return KtorMediaIoException(message, retryable = false, cause = failure, reason = refusal.reason)
}

internal fun originOrNull(uri: String): String? = runCatching { originOf(Url(uri)) }.getOrNull()

/** The servers that gave this page an answer. */
private val answeredOrigins = atomic(emptySet<String>())

/** Says that the server of [uri] let this page read an answer. */
internal fun noteAnswer(uri: String) {
    val origin = originOrNull(uri)?.takeIf { it !in answeredOrigins.value } ?: return
    answeredOrigins.update { known -> (if (known.size >= 64) known.drop(1).toSet() else known) + origin }
}

/** The rule of the browser that kept [page], the origin of the page, from an address. */
internal class BrowserRefusal(val reason: SourceFailureReason, val page: String)

/** The rule of the browser that keeps this page from [uri], or null for none, and wherever there is no browser. */
internal expect suspend fun browserRefusal(uri: String): BrowserRefusal?

/** Reads what the script of the web targets answers: the rule, a space and the page's origin, or an empty text. */
internal fun browserRefusalOf(answer: String): BrowserRefusal? = when (answer.substringBefore(' ')) {
    "insecure" -> BrowserRefusal(SourceFailureReason.InsecureAddress, answer.substringAfter(' '))
    "refused" -> BrowserRefusal(SourceFailureReason.PageNotAllowed, answer.substringAfter(' '))
    else -> null
}

private val MAY_BE_THE_NETWORK = setOf(SourceFailureReason.UnknownHost, SourceFailureReason.NoAnswer, SourceFailureReason.Other)

private fun isThisDevice(uri: String): Boolean {
    val host = runCatching { Url(uri).host }.getOrNull()?.trim('[', ']') ?: return false
    return host.equals("localhost", ignoreCase = true) || host.startsWith("127.") || host == "::1"
}

/** Where the state of the network comes from. Only tests set it. */
internal var networkOfDevice: () -> NetworkStatus? = ::platformNetworkStatus

private suspend fun deviceIsOffline(): Boolean {
    val now = CompletableDeferred<Boolean>()
    val watch = try {
        networkOfDevice()?.watch { online -> now.complete(online) } ?: return false
    } catch (_: Exception) {
        // Android gives no state to an app without the permission for it.
        return false
    }
    return watch.use { withTimeoutOrNull(STATUS_WAIT) { now.await() } == false }
}

private val STATUS_WAIT = 500.milliseconds

/** What [failure] of the platform's HTTP client says of the reason, where only this module knows its type. */
internal expect fun engineFailureReason(failure: Throwable): SourceFailureReason?
