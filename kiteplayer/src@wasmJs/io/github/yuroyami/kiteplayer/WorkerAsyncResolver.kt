@file:OptIn(KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.network.HttpReaderPolicy
import io.github.yuroyami.kiteplayer.network.KtorMediaIoResolver
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.KeyedMediaIoResolver
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The readers of a worker player that reads through the async codec module (#568). An `http` or
 * `https` address gets Ktor's reader, whose requests suspend, so a live stream that waits for its
 * next segment leaves the worker free. A `blob` address, which Ktor does not open, gets a reader of
 * synchronous requests. A blob is in the browser's memory, so its requests do not wait for a network.
 */
internal class WorkerAsyncResolver(stall: Duration) : KeyedMediaIoResolver {

    // Each wait at most 10 seconds and at most the stall timeout, as the automatic transport waits (#863).
    private val network = KtorMediaIoResolver(
        policy = minOf(10.seconds, stall).let { wait -> HttpReaderPolicy(connectTimeout = wait, readTimeout = wait, reconnectFor = stall + wait) },
    )

    private val blobs = SyncHttpResolver(stall)

    override suspend fun resolve(uri: String): MediaIo? = resolve(uri, emptyMap())

    override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? = resolve(uri, headers, itemKeys = null)

    override suspend fun resolve(uri: String, headers: Map<String, String>, itemKeys: ItemKeys?): MediaIo? =
        if (uri.startsWith("blob:", ignoreCase = true)) blobs.resolve(uri, headers, itemKeys) else network.resolve(uri, headers, itemKeys)
}
