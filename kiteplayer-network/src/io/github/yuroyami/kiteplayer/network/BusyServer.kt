package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SourceFailureReason
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Runs [open] again while the server says that it is busy, for as long as [policy] allows (#1801).
 *
 * An address that nobody answers fails at once, so a wrong one is not slower to fail. Once the server
 * has answered that it is busy, a closed port or a silence is part of the same restart and is tried
 * again too. A final answer, such as 404, ends the open whenever it comes. When the time is over, the
 * failure is the last answer of the server. [uri] is the address, which tells a lost network from a
 * server on this device.
 */
internal suspend fun whileServerIsBusy(policy: HttpReaderPolicy, uri: String, open: suspend () -> KtorMediaIo): KtorMediaIo {
    // The rule for a read, with its own limit when there is one.
    val rule = policy.retryOpenFor?.let { limit -> policy.copy(maxReconnects = 0, reconnectFor = limit) } ?: policy
    val started = TimeSource.Monotonic.markNow()
    var tries = 0
    var failed = 0
    var answer: Throwable? = null
    while (true) {
        val failure = try {
            return open()
        } catch (failure: Throwable) {
            // The caller's own cancellation ends the open. Anything else is the connection's.
            currentCoroutineContext().ensureActive()
            failure
        }
        if ((failure as? KtorMediaIoException)?.busy == true || brokeOff(failure)) {
            answer = failure
        } else if (answer == null || (failure is KtorMediaIoException && !failure.retryable)) {
            val told = failure.orNoNetwork(uri, failed)
            // A browser says too little of one failure at a server that answered before, so it is asked again at once.
            if (told !== failure || !headersMayBeHidden || (failure as? KtorMediaIoException)?.reason != SourceFailureReason.Other || ++failed > 2) throw told
            continue
        }
        val spent = started.elapsedNow()
        if (!rule.mayReconnect(tries, spent)) throw answer
        val wait = rule.waitBefore(++tries, spent, answer)
        if (rule.reconnectFor > Duration.ZERO && spent + wait > rule.reconnectFor) throw answer
        delay(wait)
    }
}

/**
 * Whether [failure] is a connection that the server took and then dropped before it answered. False for a
 * connection that was never made, and wherever the platform does not tell the two apart, as in a browser.
 */
internal expect fun brokeOff(failure: Throwable): Boolean
