package io.github.yuroyami.kiteplayer.network

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job

/**
 * A response that a reader left to look at a film's index near the end of the file, held so that the
 * reads can go on with it from [position] (#1846). Exactly one of [take] and [release] gets it: a
 * timer may release it while the reader comes back for it.
 */
internal class HeldResponse(private val body: ByteReadChannel, private val job: Job?, val position: Long) {
    private val gone = atomic(false)

    /** The body and its job, for the reader to go on with, or null when it was let go meanwhile. */
    fun take(): Pair<ByteReadChannel, Job?>? = if (gone.compareAndSet(expect = false, update = true)) body to job else null

    /** Closes the response, and with it a connection that serves nothing else. False when it was already gone. */
    fun release(): Boolean {
        if (!gone.compareAndSet(expect = false, update = true)) return false
        body.cancel()
        job?.cancel()
        return true
    }
}
