package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.HlsLowLatencyPlaylist
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The reads of a low-latency HLS stream (#458), between the variant switch and the server. The
 * switch asks it for every address it opens. See `HlsLowLatency.kt` in kiteplayer-adaptive for
 * what FFmpeg is given.
 *
 * - A media playlist in [playlists] is read whole. Its first read decides: a blocking low-latency
 *   playlist is served as [HlsLowLatencyPlaylist] writes it, and any other is passed on as it is
 *   from then on, so a stream without the tags reads as it always did.
 * - Each later read of a low-latency playlist is a blocking reload, which the server answers once
 *   the part after the newest one read exists.
 * - The part a playlist hints at is opened at once, in [lifetime], and that reader is what the
 *   switch gets when it asks for the part. Hinted parts nobody asked for are closed as newer ones
 *   come, and when [lifetime] ends.
 * - [window] is told the distance from the edge the playlist asks for, which the engine's live
 *   catch-up holds.
 */
internal class HlsLowLatencyReads(
    private val playlists: Set<String>,
    private val upstream: suspend (String) -> MediaIo?,
    lifetime: Job,
    /** Told the distance from the edge each low-latency read asks for. */
    private val window: HlsLiveWindow? = null,
) {
    private class Feed(val playlist: HlsLowLatencyPlaylist, var base: String)

    // Supervised, because a server may drop a part it announced, and one failed early request
    // would otherwise cancel every one after it (#1089).
    private val scope = CoroutineScope(SupervisorJob(lifetime) + Dispatchers.Default)
    private val lock = Mutex()
    private val feeds = HashMap<String, Feed>()
    private val plain = HashSet<String>()
    private val reading = HashMap<String, Mutex>()

    /** The parts opened early, by address, oldest first. Under [lock]. */
    private val hinted = LinkedHashMap<String, Deferred<MediaIo?>>()

    init {
        lifetime.invokeOnCompletion { dropHints() }
    }

    /** Opens [address] for the switch: a playlist as FFmpeg is to read it, a hinted part as it was opened early. */
    suspend fun open(address: String): MediaIo? {
        if (address !in playlists) return hintedPart(address) ?: upstream(address)
        if (lock.withLock { address in plain }) return upstream(address)
        val once = lock.withLock { reading.getOrPut(address) { Mutex() } }
        return once.withLock {
            val feed = lock.withLock { feeds[address] }
            val query = feed?.playlist?.reload
            val url = if (feed != null && query != null) withQuery(feed.base, query) else address
            val reader = upstream(url) ?: (if (url != address) upstream(address) else null) ?: return@withLock null
            val (bytes, location) = try {
                readPlaylist(reader, address) to withoutReloadQuery(reader.location ?: url)
            } finally {
                reader.close()
            }
            BytesMediaIo(accept(address, bytes, location), location)
        }
    }

    /**
     * [bytes], the playlist at [address] read from [location], as FFmpeg is to be given it: as
     * [HlsLowLatencyPlaylist] writes it while the playlist is a low-latency one, and as it is
     * otherwise.
     */
    suspend fun accept(address: String, bytes: ByteArray, location: String): ByteArray {
        val feed = lock.withLock { feeds[address] } ?: Feed(HlsLowLatencyPlaylist(), location)
        val served = feed.playlist.read(bytes.decodeToString(), location)
        if (served == null) {
            lock.withLock { if (address !in feeds) plain += address }
            return bytes
        }
        feed.base = location
        lock.withLock { feeds[address] = feed }
        holdBackOf(bytes.decodeToString())?.let { window?.holdBack(it) }
        feed.playlist.hint?.let { hint(it) }
        return served.encodeToByteArray()
    }

    /** Opens the hinted part at [address] now, once. */
    private suspend fun hint(address: String) {
        val stale = lock.withLock {
            if (address in hinted) return
            hinted[address] = scope.async { upstream(address) }
            val over = hinted.size - MAX_HINTS
            if (over <= 0) emptyList() else hinted.keys.take(over).mapNotNull { hinted.remove(it) }
        }
        stale.forEach(::discard)
    }

    /** The reader opened early for [address], or null when none was. */
    private suspend fun hintedPart(address: String): MediaIo? {
        val early = lock.withLock { hinted.remove(address) } ?: return null
        return try {
            early.await()
        } catch (failure: Throwable) {
            if (!currentCoroutineContext().isActive) {
                discard(early)
                throw failure
            }
            // The part is asked for again, as it would have been without the hint.
            null
        }
    }

    /** Closes every part opened early and not asked for. The end of [lifetime] calls it, which cannot wait for [lock]. */
    private fun dropHints() {
        fun drop() {
            val all = ArrayList(hinted.values)
            hinted.clear()
            all.forEach(::discard)
        }
        if (lock.tryLock()) {
            try { drop() } finally { lock.unlock() }
        } else {
            CoroutineScope(Dispatchers.Default).launch { lock.withLock { drop() } }
        }
    }

    private fun discard(early: Deferred<MediaIo?>) {
        early.invokeOnCompletion { failure -> if (failure == null) runCatching { early.getCompletedOrNull()?.close() } }
        early.cancel()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Deferred<MediaIo?>.getCompletedOrNull(): MediaIo? = if (isCompleted && !isCancelled) getCompleted() else null

    private companion object {
        /**
         * The distance from the edge that the low-latency playlist [text] asks for, in
         * microseconds: its `PART-HOLD-BACK`, or three part targets, the least RFC 8216bis allows.
         */
        fun holdBackOf(text: String): Long? {
            var partTarget: Double? = null
            var holdBack: Double? = null
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                when {
                    trimmed.startsWith("#EXT-X-PART-INF:") ->
                        partTarget = parseHlsAttributes(trimmed.substringAfter(':'))["PART-TARGET"]?.toDoubleOrNull()
                    trimmed.startsWith("#EXT-X-SERVER-CONTROL:") ->
                        holdBack = parseHlsAttributes(trimmed.substringAfter(':'))["PART-HOLD-BACK"]?.toDoubleOrNull()
                }
            }
            val seconds = holdBack?.takeIf { it.isFinite() && it > 0.0 } ?: partTarget?.takeIf { it.isFinite() && it > 0.0 }?.times(3) ?: return null
            return (seconds * 1_000_000).toLong()
        }

        /** Parts opened early and not asked for yet: a few, as a playlist hints at one part at a time. */
        const val MAX_HINTS = 4

        fun withQuery(address: String, query: String): String {
            val fragment = address.indexOf('#')
            val plain = if (fragment < 0) address else address.substring(0, fragment)
            return plain + (if ('?' in plain) "&" else "?") + query
        }

        /** [address] without the `_HLS_msn` and `_HLS_part` a blocking reload added. */
        fun withoutReloadQuery(address: String): String {
            val at = address.indexOf('?')
            if (at < 0) return address
            val kept = address.substring(at + 1).split('&').filterNot { it.startsWith("_HLS_msn=") || it.startsWith("_HLS_part=") }
            return address.substring(0, at) + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        }
    }
}
