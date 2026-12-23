@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/** Reference-counted analysis ownership. Keys use identity, just like attached player taps. */
@KitePlayerInternalApi
@HiddenFromObjC
public class AudioVizSessions<K : Any> internal constructor(
    private val attach: (K, AudioVizFeed) -> Unit,
    private val detach: (K, AudioVizFeed) -> Unit,
    private val create: () -> AudioVizFeed = { AudioVizFeed() },
) {
    private class Entry<K>(val key: K, val feed: AudioVizFeed) {
        val references = AtomicInt(1)

        fun retain(): Boolean {
            while (true) {
                val count = references.load()
                if (count == 0) return false
                if (references.compareAndSet(count, count + 1)) return true
            }
        }
    }

    /** One share of a feed. The last one to close ends the feed. */
    public class Lease internal constructor(public val feed: AudioVizFeed, private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    private val active = AtomicReference<List<Entry<K>>>(emptyList())

    /**
     * Shares the feed for [key], or makes one. [configure] runs before a new feed attaches, because
     * attaching starts its song scanner, and on a shared feed it runs as the newest view's say (#289).
     */
    public fun acquire(key: K, configure: (AudioVizFeed) -> Unit = {}): Lease {
        while (true) {
            val entries = active.load()
            val found = entries.firstOrNull { it.key === key }
            if (found != null) {
                if (found.retain()) {
                    configure(found.feed)
                    return lease(found)
                }
                remove(found)
                continue
            }
            val fresh = Entry(key, create())
            if (!active.compareAndSet(entries, entries + fresh)) {
                fresh.feed.close()
                continue
            }
            try {
                configure(fresh.feed)
                attach(key, fresh.feed)
            } catch (failure: Throwable) {
                remove(fresh)
                fresh.feed.close()
                throw failure
            }
            return lease(fresh)
        }
    }

    private fun lease(entry: Entry<K>): Lease = Lease(entry.feed) {
        if (entry.references.fetchAndAdd(-1) == 1) {
            remove(entry)
            try {
                detach(entry.key, entry.feed)
            } finally {
                entry.feed.close()
            }
        }
    }

    private fun remove(entry: Entry<K>) {
        while (true) {
            val entries = active.load()
            if (entries.none { it === entry }) return
            if (active.compareAndSet(entries, entries.filterNot { it === entry })) return
        }
    }
}

/**
 * Like [AudioVizSessions.acquire], but answers null when [key] refuses the feed because it is
 * closed. A closed player throws [IllegalStateException] from every command, and a view composed
 * after that should show the empty picture rather than crash its composition.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun <K : Any> AudioVizSessions<K>.acquireOrNull(
    key: K,
    configure: (AudioVizFeed) -> Unit = {},
): AudioVizSessions.Lease? = try {
    acquire(key, configure)
} catch (_: IllegalStateException) {
    null
}

/** The feeds of the players of this process, one for each player that something listens to. */
@KitePlayerInternalApi
@HiddenFromObjC
public val playerAudioVizSessions: AudioVizSessions<KitePlayer> = AudioVizSessions<KitePlayer>(
    attach = { player, feed ->
        player.attachAudioTap(feed)
        // A state gives frames to its views alone, so without one nobody reads the extra outputs (#1124).
        feed.unwatchedOutputs = 0
        feed.startSongScan(PlayerScanSource(player))
    },
    detach = { player, feed ->
        try {
            player.detachAudioTap(feed)
        } catch (_: IllegalStateException) {
            // A closed player refuses every command; closing already detached everything.
        }
    },
)
