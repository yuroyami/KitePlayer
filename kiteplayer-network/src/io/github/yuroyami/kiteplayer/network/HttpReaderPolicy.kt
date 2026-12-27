package io.github.yuroyami.kiteplayer.network

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long the HTTP reader, [KtorMediaIo], waits for a server, and how it recovers when a
 * connection drops.
 *
 * The reader enforces these limits itself, with coroutine timeouts, so they hold with every Ktor
 * engine and with a client that the application supplies. A wait that passes its limit fails with
 * [KtorMediaIoException], and during a read that failure makes the reader reconnect.
 */
public class HttpReaderPolicy(
    /**
     * The longest wait for the connection and the response headers of one request. A seek sends a
     * new request, so this limits a seek too.
     */
    public val connectTimeout: Duration = 10.seconds,
    /** The longest wait for the next bytes of a response that has started. */
    public val readTimeout: Duration = 10.seconds,
    /**
     * How many times one read may reconnect after a failure, a read timeout or a response that
     * ended early. Each reconnect is a `Range` request at the byte the reader reached. Zero turns
     * recovery off. The count belongs to one read, so a connection that drops now and then never
     * uses it up.
     */
    public val maxReconnects: Int = 5,
    /** The wait before the first reconnect of a read. Each later wait is twice as long. */
    public val initialBackoff: Duration = 500.milliseconds,
    /** The longest wait between two reconnects. */
    public val maxBackoff: Duration = 4.seconds,
    /**
     * When above zero, a read keeps reconnecting until this long has passed since the reader last
     * received a byte, and [maxReconnects] does not limit it (#863). The open of a related reader,
     * such as a segment, keeps trying for this long. [Duration.INFINITE] reconnects for ever. Zero,
     * the default, counts reconnects with [maxReconnects] instead.
     */
    public val reconnectFor: Duration = Duration.ZERO,
    /**
     * How long the open of an item goes on while the server answers that it is busy: with 408, 429 or any
     * 5xx status but 501 and 505, or with a connection that it drops before the answer (#1801). Null, the default, goes by
     * the rule for a read, so by [reconnectFor] or [maxReconnects]. Zero fails at the first such answer. An
     * unknown host, a closed port and an answer such as 404 always fail at once.
     */
    public val retryOpenFor: Duration? = null,
) {
    /** The constructor from before [reconnectFor], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        connectTimeout: Duration = 10.seconds,
        readTimeout: Duration = 10.seconds,
        maxReconnects: Int = 5,
        initialBackoff: Duration = 500.milliseconds,
        maxBackoff: Duration = 4.seconds,
    ) : this(connectTimeout, readTimeout, maxReconnects, initialBackoff, maxBackoff, reconnectFor = Duration.ZERO)

    init {
        require(connectTimeout > Duration.ZERO) { "connectTimeout must be positive, was $connectTimeout" }
        require(readTimeout > Duration.ZERO) { "readTimeout must be positive, was $readTimeout" }
        require(maxReconnects >= 0) { "maxReconnects must not be negative, was $maxReconnects" }
        require(initialBackoff >= Duration.ZERO) { "initialBackoff must not be negative, was $initialBackoff" }
        require(maxBackoff >= initialBackoff) {
            "maxBackoff ($maxBackoff) must not be shorter than initialBackoff ($initialBackoff)"
        }
        require(retryOpenFor == null || retryOpenFor >= Duration.ZERO) { "retryOpenFor must not be negative, was $retryOpenFor" }
        require(reconnectFor >= Duration.ZERO) { "reconnectFor must not be negative, was $reconnectFor" }
    }

    /**
     * True when a read may reconnect again after [reconnects] reconnects, [quiet] after the reader
     * last received a byte.
     */
    internal fun mayReconnect(reconnects: Int, quiet: Duration): Boolean =
        if (reconnectFor > Duration.ZERO) quiet < reconnectFor else reconnects < maxReconnects

    /** The wait before reconnect number [reconnect] of one read, counting from one. */
    internal fun backoff(reconnect: Int): Duration {
        var wait = initialBackoff
        repeat(reconnect - 1) { wait = minOf(wait * 2, maxBackoff) }
        return minOf(wait, maxBackoff)
    }

    /**
     * The wait before attempt number [attempt] after [failure], when the last byte came [quiet] ago:
     * the backoff, or as long as the server asked for when that is longer (#1170). Throws when the
     * server asks for more time than the attempts that are left would take, because asking it sooner
     * only gets the same answer.
     */
    internal fun waitBefore(attempt: Int, quiet: Duration, failure: Throwable): Duration {
        val own = backoff(attempt)
        val refused = failure as? KtorMediaIoException
        val asked = refused?.retryAfter ?: return own
        val left = if (reconnectFor > Duration.ZERO) {
            reconnectFor - quiet
        } else {
            maxOf(maxBackoff, (attempt..maxReconnects).fold(Duration.ZERO) { sum, each -> sum + backoff(each) })
        }
        if (asked > left) {
            throw KtorMediaIoException(
                "${refused.message}; it asks to wait $asked, and the reader tries for $left more", retryable = false,
                retryAfter = asked, status = refused.status, reason = refused.reason,
            )
        }
        return maxOf(own, asked)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HttpReaderPolicy) return false
        return connectTimeout == other.connectTimeout &&
            readTimeout == other.readTimeout &&
            maxReconnects == other.maxReconnects &&
            initialBackoff == other.initialBackoff &&
            maxBackoff == other.maxBackoff &&
            reconnectFor == other.reconnectFor &&
            retryOpenFor == other.retryOpenFor
    }

    override fun hashCode(): Int {
        var result = connectTimeout.hashCode()
        result = 31 * result + readTimeout.hashCode()
        result = 31 * result + maxReconnects.hashCode()
        result = 31 * result + initialBackoff.hashCode()
        result = 31 * result + maxBackoff.hashCode()
        result = 31 * result + reconnectFor.hashCode()
        result = 31 * result + retryOpenFor.hashCode()
        return result
    }

    override fun toString(): String =
        "HttpReaderPolicy(connectTimeout=$connectTimeout, readTimeout=$readTimeout, " +
            "maxReconnects=$maxReconnects, initialBackoff=$initialBackoff, maxBackoff=$maxBackoff, " +
            "reconnectFor=$reconnectFor, retryOpenFor=$retryOpenFor)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        connectTimeout: Duration = this.connectTimeout,
        readTimeout: Duration = this.readTimeout,
        maxReconnects: Int = this.maxReconnects,
        initialBackoff: Duration = this.initialBackoff,
        maxBackoff: Duration = this.maxBackoff,
        reconnectFor: Duration = this.reconnectFor,
        retryOpenFor: Duration? = this.retryOpenFor,
    ): HttpReaderPolicy = HttpReaderPolicy(
        connectTimeout = connectTimeout,
        readTimeout = readTimeout,
        maxReconnects = maxReconnects,
        initialBackoff = initialBackoff,
        maxBackoff = maxBackoff,
        reconnectFor = reconnectFor,
        retryOpenFor = retryOpenFor,
    )

    /** The copy from before [reconnectFor], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        connectTimeout: Duration = this.connectTimeout,
        readTimeout: Duration = this.readTimeout,
        maxReconnects: Int = this.maxReconnects,
        initialBackoff: Duration = this.initialBackoff,
        maxBackoff: Duration = this.maxBackoff,
    ): HttpReaderPolicy = copy(
        connectTimeout = connectTimeout,
        readTimeout = readTimeout,
        maxReconnects = maxReconnects,
        initialBackoff = initialBackoff,
        maxBackoff = maxBackoff,
        reconnectFor = reconnectFor,
    )
}
