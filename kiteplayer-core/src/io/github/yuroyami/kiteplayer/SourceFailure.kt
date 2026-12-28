@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.platformFailureReason
import io.github.yuroyami.kiteplayer.spi.ResourceGone

/**
 * Why the bytes of an item could not be reached. [PlaybackError.SourceUnavailable.reason] holds it, so an
 * app can choose its own words and decide whether to offer another try.
 */
public enum class SourceFailureReason {
    /** There is no such file: a missing file on the device or on a share, or the answer 404 or 410. */
    NotFound,

    /** The server knows the file and refuses it: the answer 401, 402, 403, 407 or 451. A new login may help. */
    NotAllowed,

    /** The server is overloaded or broken for now: the answer 408, 429, or 5xx but 501 and 505. */
    ServerBusy,

    /** The device has no network. */
    NoNetwork,

    /** No server has the name in the address. */
    UnknownHost,

    /** The server did not answer: a closed port, silence, a connection that broke, or no secure connection. */
    NoAnswer,

    /** The device does not trust the certificate of the server. */
    CertificateNotTrusted,

    /** The file is there, and the app may not read it. */
    NoFileAccess,

    /**
     * The server works, and does not allow this web page to read from it (CORS). Only on the web, and the server has to
     * change: `docs/web-page-rules.md` lists the headers that it must send. Opening the item again changes nothing.
     */
    PageNotAllowed,

    /**
     * The address is `http` and the page is `https`, so the browser never sends the request. Only on the web. The media
     * needs an `https` address.
     */
    InsecureAddress,

    /** Something else, or a cause that the platform hides. A browser hides why a request failed. */
    Other,
    ;

    public companion object {
        /** The reason that the HTTP answer [status] gives, in place of a file. [Other] for an answer that says nothing of it. */
        public fun ofHttpStatus(status: Int): SourceFailureReason = when (status) {
            404, 410 -> NotFound
            401, 402, 403, 407, 451 -> NotAllowed
            408, 429 -> ServerBusy
            501, 505 -> Other
            in 500..599 -> ServerBusy
            else -> Other
        }
    }
}

/**
 * A failure that knows why a source could not be reached. The player copies what it says into
 * [PlaybackError.SourceUnavailable] when a reader fails with an exception that implements it, or that has
 * such an exception among its causes. The readers of the library do so. Let the exceptions of your own
 * [MediaIo] implement it, and an app hears the same reasons from your reader.
 */
public interface SourceFailure {
    /** Why the source could not be reached. */
    public val reason: SourceFailureReason

    /** The HTTP status that the server answered, or null when there was none. */
    public val httpStatus: Int? get() = null

    /** How many milliseconds the server asks to wait before the next request, or null when it did not say. */
    public val retryAfterMillis: Long? get() = null
}

/** What this failure or the nearest of its causes says of the source, or null when none knows. */
internal fun Throwable.sourceFailure(): SourceFailure? {
    var next: Throwable? = this
    repeat(8) {
        val failure = next ?: return null
        when {
            failure is SourceFailure -> return failure
            failure is PlaybackException -> (failure.error as? PlaybackError.SourceUnavailable)?.let { return Known(it.reason, it.httpStatus, it.retryAfterMillis) }
            failure is ResourceGone -> return Known(SourceFailureReason.NotFound)
            else -> platformFailureReason(failure)?.let { return Known(it) }
        }
        next = failure.cause
    }
    return null
}

private class Known(
    override val reason: SourceFailureReason,
    override val httpStatus: Int? = null,
    override val retryAfterMillis: Long? = null,
) : SourceFailure
