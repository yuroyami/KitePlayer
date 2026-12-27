package io.github.yuroyami.kiteplayer.srt

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.TransportStats
import io.github.yuroyami.kiteplayer.io.openOn
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The MPEG-TS bytes of one SRT connection, as a live reader with no size and no seek. A loop on
 * the IO dispatcher owns the socket and queues each packet's payload in order; [read] takes from
 * that queue and suspends while it is empty. When the queue overflows, the oldest payload goes.
 */
internal class SrtMediaIo private constructor(private val receiver: SrtReceiver) : MediaIo {
    private val loop = CoroutineScope(SupervisorJob() + srtDispatcher)
    private var chunk: ByteArray? = null
    private var position = 0

    init {
        loop.launch { receiver.run() }
    }

    override val size: Long? get() = null
    override val seekable: Boolean get() = false

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var current = chunk
        if (current == null || position >= current.size) {
            val next = receiver.output.receiveCatching()
            next.exceptionOrNull()?.let { throw it }
            current = next.getOrNull() ?: return -1
            chunk = current
            position = 0
        }
        val count = minOf(length, current.size - position)
        current.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun seek(position: Long): Unit = throw UnsupportedOperationException("An SRT stream is live and cannot seek")

    // The loop ends by itself once the receiver is closed, and it closes the socket on its way out.
    override fun close() {
        receiver.close()
    }

    internal fun stats(): SrtStats = receiver.stats()

    override fun transportStats(): TransportStats = receiver.transport()

    companion object {
        /** Connects to [address], as a caller or a listener, and starts the receive loop. */
        suspend fun open(address: SrtAddress): SrtMediaIo = openOn(srtDispatcher) {
            val context = currentCoroutineContext()
            val active = { context.isActive }
            SrtMediaIo(if (address.listener) SrtReceiver.listen(address, active = active) else SrtReceiver.call(address, active = active))
        }
    }
}

/** Finds the SRT reader through discovery, for `srt://` addresses only. */
internal class SrtMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.srt"

    override fun create(): MediaIoResolver = MediaIoResolver { uri -> SrtAddress.parse(uri)?.let { SrtMediaIo.open(it) } }

    /**
     * With a proxy set, an SRT connection would go past it, so an `srt://` address fails with
     * [PlaybackError.ConfigurationInvalid] and every other address is left to other providers
     * (#1005). The player refuses such an item before it asks any provider, and this resolver
     * refuses it again for a caller that asks it directly.
     */
    override fun createWith(context: OpenContext): MediaIoResolver? =
        if (context.proxy == null) null else MediaIoResolver { uri -> if (SrtAddress.parse(uri) != null) refuseBehindProxy() else null }

    private fun refuseBehindProxy(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("an srt item cannot go through the proxy"))
}
