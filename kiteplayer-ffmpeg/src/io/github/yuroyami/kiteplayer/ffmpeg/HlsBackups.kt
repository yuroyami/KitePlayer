package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.network.HlsBackup
import io.github.yuroyami.kiteplayer.network.PathwayClone
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException

/**
 * The backup variants of an HLS stream, tried when an address fails (#440), as RFC 8216 asks of a
 * client given redundant variants. Each address under a playlist that has backups opens at the
 * location the stream is on, and, when that fails, at each backup in the master's order. The one
 * that answers is where every later address under that playlist goes first, its reloads included,
 * so a server that went down costs one failed request. The switch is logged once.
 *
 * An address is moved by its path below its playlist: everything after the playlist's last `/` is
 * kept, so a segment named relative to the playlist keeps its name and its query, and the playlist
 * itself moves to its backup's. A backup's playlist reaches FFmpeg from the backup's address, which
 * it then resolves the segments against, as after a redirect, so a backup that names its segments
 * otherwise plays too. An address under no such playlist opens as it is.
 *
 * Content steering moves the stream the same way, before anything fails (#1426): [steer] takes the
 * networks in the order the service wants them, and [beforeOpen] runs at each open, so the service
 * is asked again in time.
 */
internal class HlsFailover(backups: List<HlsBackup>, base: String, private val beforeOpen: suspend () -> Unit = {}) {

    private class Place(val address: String, val pathway: String?)

    /** One playlist, by all the places it is at. The state behind [lock], except [listed]. */
    private class Playlist(val listed: List<Place>, val stableId: String?, val isRendition: Boolean) {
        /** The places the master lists, its own first, then those of the clones. */
        var places = listed

        /** Where the stream is, in [places]. */
        var current = 0

        /** The addresses it had on clones that are gone or have changed, which FFmpeg may still ask for. */
        val former = ArrayList<String>()
    }

    /** The playlists with a backup, and all of those of a steered stream. */
    private val sets: List<Playlist> = backups.map { backup ->
        val places = (listOf(backup.primary) + backup.alternatives)
            .mapIndexed { index, written -> Place(Playlists.resolve(base, written), backup.pathways.getOrNull(index)) }
            .distinctBy { it.address }
        Playlist(places, backup.stableId, backup.isRendition) to (places.size > 1 || backup.alternatives.isEmpty())
    }.filter { it.second }.map { it.first }

    private val lock = SynchronizedObject()

    /** True when nothing has a backup, so every address opens as it is. */
    val isEmpty: Boolean get() = sets.isEmpty()

    /** The network that the stream is read from now, or null when the master named none. */
    fun pathway(): String? = synchronized(lock) { sets.firstOrNull()?.let { it.places[it.current].pathway } }

    /**
     * Moves every playlist to the first of [order] that it has a location on, and leaves the others where they are.
     * The [clones] are first added to the places of each playlist that is on the network they are made from (#1583).
     */
    fun steer(order: List<String>, clones: List<PathwayClone> = emptyList()) {
        val before = pathway()
        synchronized(lock) {
            for (set in sets) {
                clone(set, clones)
                val at = order.firstNotNullOfOrNull { wanted -> set.places.indexOfFirst { it.pathway == wanted }.takeIf { it >= 0 } } ?: continue
                // Two backups may be on one network, and the one that answered is kept.
                if (set.places[set.current].pathway != set.places[at].pathway) set.current = at
            }
        }
        val after = pathway()
        if (after != before) KiteLog.log("KiteHls", "the service moved the stream from pathway $before to $after")
    }

    private fun clone(set: Playlist, clones: List<PathwayClone>) {
        val places = set.listed.toMutableList()
        for (clone in clones) {
            if (places.any { it.pathway == clone.id }) continue
            val from = places.firstOrNull { it.pathway == clone.base } ?: continue
            places += Place(clone.playlist(from.address, set.stableId, set.isRendition), clone.id)
        }
        val on = set.places[set.current]
        for (gone in set.places) if (places.none { it.address == gone.address } && gone.address !in set.former) set.former += gone.address
        while (set.former.size > MAX_FORMER) set.former.removeAt(0)
        set.places = places
        set.current = places.indexOfFirst { it.address == on.address }.takeIf { it >= 0 && places[it].pathway == on.pathway }
            ?: places.indexOfFirst { it.pathway == on.pathway }.coerceAtLeast(0)
    }

    /**
     * Opens [address] through [open] at the location its playlist is on, and at each other location
     * while one fails. Null when the reader refuses the address itself, as it would have without a
     * backup. Throws the first failure when every location fails.
     */
    suspend fun open(address: String, open: suspend (String) -> MediaIo?): MediaIo? {
        beforeOpen()
        val (set, from) = synchronized(lock) { locate(address) } ?: return open(address)
        val (locations, start) = synchronized(lock) { set.places to set.current }
        var failure: Exception? = null
        for (step in locations.indices) {
            val at = (start + step) % locations.size
            val target = moved(address, from, locations[at].address) ?: continue
            val opened = try {
                open(target)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                failure = failure ?: failed
                continue
            }
            if (opened == null) {
                if (target == address) return null
                continue
            }
            if (at != start) settle(set, locations[start], locations[at], failure)
            return opened
        }
        throw failure ?: IllegalStateException("no location of $address could be opened")
    }

    /**
     * The playlist that [address] is, or else is under, and the place it is at, the most specific
     * playlist first: a rendition's own playlist wins over the variant beside it.
     */
    private fun locate(address: String): Pair<Playlist, String>? {
        fun Playlist.addresses() = places.map { it.address } + former
        sets.firstOrNull { address in it.addresses() }?.let { return it to address }
        var best: Pair<Playlist, String>? = null
        var bestLength = -1
        for (set in sets) {
            for (location in set.addresses()) {
                if (moved(address, location, location) == null) continue
                val length = directory(location).length
                if (length > bestLength) {
                    best = set to location
                    bestLength = length
                }
            }
        }
        return best
    }

    private fun settle(set: Playlist, from: Place, to: Place, failure: Exception?) {
        val moved = synchronized(lock) {
            val at = set.places.indexOfFirst { it === to }
            if (at < 0 || set.places[set.current] !== from) {
                false
            } else {
                set.current = at
                true
            }
        }
        if (moved) {
            KiteLog.log(
                "KiteHls",
                "${MediaItem(from.address).label} failed (${failure?.message}); its stream now comes from the backup " +
                    MediaItem(to.address).label,
            )
        }
    }

    internal companion object {
        private const val MAX_FORMER = 32

        /**
         * [address] moved from the playlist at [from] to the one at [to]: [to] itself for [from]
         * itself, and otherwise what follows the last `/` of [from]'s path put after the last `/` of
         * [to]'s. Null when [address] is not under [from].
         */
        fun moved(address: String, from: String, to: String): String? {
            if (address == from) return to
            val source = directory(from)
            if (!address.startsWith(source)) return null
            return directory(to) + address.substring(source.length)
        }

        /** [address] up to and including the last `/` of its path, with its query and fragment gone. */
        fun directory(address: String): String {
            val bare = address.substringBefore('#').substringBefore('?')
            val pathStart = bare.indexOf("://").let { if (it < 0) 0 else bare.indexOf('/', it + 3) }
            if (pathStart < 0) return "$bare/"
            return bare.substring(0, bare.lastIndexOf('/') + 1)
        }
    }
}
