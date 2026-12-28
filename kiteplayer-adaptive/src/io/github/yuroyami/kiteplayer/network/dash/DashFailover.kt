package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.network.PathwayClone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/**
 * The other locations of a manifest's segments, tried when one fails (#440), as dash.js and the
 * DVB-DASH guidelines do. Each open of an address under a base that the manifest names other
 * locations for goes to the location this reader is on, and, when that fails, to the next one in
 * the manifest's order, leaving those on the same `serviceLocation` as one that failed for last.
 * The one that answers is where every later address under that base goes first, so a server that
 * went down costs one failed request and not one per segment. The switch is logged once.
 *
 * Where a reader starts is DVB's choice (ETSI TS 103 285, 10.8.2.1) when the manifest states a
 * priority or a weight: among the locations of the lowest priority, one at random in proportion to
 * its weight, so the players of one service share its networks as the manifest says. A manifest
 * that states neither starts at its first location, as the document orders them.
 *
 * Content steering decides before any of that (#1426): [steer] takes the `serviceLocation`s in the
 * order the service wants them, moves every base to the first one it has, and starts a base met
 * later there. The networks it clones from others join the locations of each base that has the
 * network they are made from (#1583). [beforeOpen] runs at each open, so the service is asked again in time.
 *
 * An address is moved from one location to another by its path below the base: everything after
 * the base's last `/` is kept, so a segment named relative to the base keeps its name and its
 * query. An address that is not under any such base, such as one a template names absolutely,
 * opens as it is.
 */
internal class DashFailover(
    sets: List<DashBaseUrls>,
    private val random: Random = Random.Default,
) {
    private val lock = Mutex()

    /** The bases, the most specific first, so a representation's own base wins over its Period's. */
    private var sets: List<DashBaseUrls> = sorted(sets)

    /** The bases as the manifest lists them, without the clones. */
    private var listed: List<DashBaseUrls> = sets

    /** The clones by their id, each after the clones that it is made from (#1583). */
    private var clones: Map<String, List<PathwayClone>> = emptyMap()

    /**
     * For each base, by its primary address, the address of the location this reader is on. An
     * address and not a place in the list, because a refreshed list can reorder or drop locations:
     * an index kept across one sent the reader to another server, or past the end of the list,
     * which threw after a segment had opened and lost its reader (#440).
     */
    private val current = HashMap<String, String>()

    /** The `serviceLocation`s in the order the service wants them, or empty while it said nothing (#1426). */
    private var order: List<String> = emptyList()

    /** Runs before each open, off the lock. Set once, before the first. */
    var beforeOpen: suspend () -> Unit = {}

    /** Takes [wanted], the `serviceLocation`s in the order the service wants them (#1426), with the [made] ones among them. */
    suspend fun steer(wanted: List<String>, made: List<PathwayClone> = emptyList()) {
        val moves = lock.withLock {
            order = wanted
            val chains = LinkedHashMap<String, List<PathwayClone>>()
            for (clone in made) if (clone.id !in chains) chains[clone.id] = chains[clone.base].orEmpty() + clone
            clones = chains
            sets = sorted(listed.map(::withClones))
            sets.mapNotNull { set ->
                val to = set.locations.getOrNull(steered(set) ?: return@mapNotNull null) ?: return@mapNotNull null
                val from = current[set.primary]?.let { address -> set.locations.firstOrNull { it.url == address } }
                // Two locations may be on one network, and the one that answered is kept.
                if (from != null && from.serviceLocation == to.serviceLocation) return@mapNotNull null
                current[set.primary] = to.url
                from?.let { shownUri(it.url) to shownUri(to.url) }
            }
        }
        for ((from, to) in moves) KiteLog.log("KiteDash", "the service moved the segments of $from to $to")
    }

    /** The `serviceLocation` the segments come from now, or null while nothing was opened or none is named. */
    suspend fun serviceLocation(): String? = lock.withLock {
        sets.firstNotNullOfOrNull { set -> set.locations.firstOrNull { it.url == current[set.primary] }?.serviceLocation }
    }

    /** The place in [set] of the first location that [order] names, or null. */
    private fun steered(set: DashBaseUrls): Int? =
        order.firstNotNullOfOrNull { wanted -> set.locations.indexOfFirst { it.serviceLocation == wanted }.takeIf { it >= 0 } }

    /**
     * Takes the bases of a manifest fetched again. A base this reader already moved stays where it
     * went while that location is still listed, and starts again by the manifest's rules if not.
     */
    suspend fun update(next: List<DashBaseUrls>) = lock.withLock {
        listed = next
        sets = sorted(next.map(::withClones))
    }

    /** [set] with the clones of its networks, in the order of the file. A clone of a network it does not have is left out. */
    private fun withClones(set: DashBaseUrls): DashBaseUrls {
        if (clones.isEmpty()) return set
        val places = set.locations.toMutableList()
        for ((id, chain) in clones) {
            if (places.any { it.serviceLocation == id }) continue
            val from = places.firstOrNull { it.serviceLocation == chain.last().base } ?: continue
            places += DashBaseUrl(chain.last().address(from.url), serviceLocation = id)
        }
        return DashBaseUrls(set.primary, places)
    }

    /** [url] with the query values of the network [on], which every address of a clone has. */
    private fun withQuery(url: String, on: String?): String =
        clones[on].orEmpty().fold(url) { address, clone -> clone.withQuery(address) }

    /**
     * Opens [url] through [open], at the location its base is on, and at each other location in
     * turn while one fails. Throws the first failure when every location fails.
     */
    suspend fun <T> open(url: String, open: suspend (String) -> T): T {
        beforeOpen()
        val found = lock.withLock {
            sets.firstOrNull { moved(url, it.primary, it.primary) != null }?.let { set ->
                val on = current[set.primary]?.let { address -> set.locations.indexOfFirst { it.url == address } }?.takeIf { it >= 0 }
                    ?: startOf(set).also { current[set.primary] = set.locations[it].url }
                set to on
            }
        }
        val (set, start) = found ?: return open(url)
        val locations = set.locations
        var failure: Exception? = null
        val failedNetworks = HashSet<String>()

        suspend fun attempt(index: Int): Result<T>? {
            val target = moved(url, set.primary, locations[index].url)?.let { withQuery(it, locations[index].serviceLocation) } ?: return null
            return try {
                Result.success(open(target))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failed: Exception) {
                failure = failure ?: failed
                locations[index].serviceLocation?.let(failedNetworks::add)
                null
            }
        }

        // The location this reader is on, then the rest in the manifest's order, and those on a
        // network that already failed once the others have.
        val later = ArrayList<Int>()
        for (step in locations.indices) {
            val index = (start + step).mod(locations.size)
            val network = locations[index].serviceLocation
            if (step > 0 && network != null && network in failedNetworks) {
                later += index
                continue
            }
            attempt(index)?.let { opened ->
                if (index != start) settle(set, start, index, failure)
                return opened.getOrThrow()
            }
        }
        for (index in later) {
            attempt(index)?.let { opened ->
                settle(set, start, index, failure)
                return opened.getOrThrow()
            }
        }
        throw failure ?: IllegalStateException("no location of ${shownUri(url)} could be opened")
    }

    /**
     * Moves [set]'s base from the location at [from] to the one at [to], both of [set]'s own list,
     * unless another open moved it first. Only addresses cross the lock, so a refresh in between
     * cannot make one list's place name another list's location.
     */
    private suspend fun settle(set: DashBaseUrls, from: Int, to: Int, failure: Exception?) {
        val fromUrl = set.locations[from].url
        val toUrl = set.locations[to].url
        val moved = lock.withLock {
            if (current[set.primary] != fromUrl) return@withLock false
            current[set.primary] = toUrl
            true
        }
        if (moved) {
            KiteLog.log(
                "KiteDash",
                "${shownUri(fromUrl)} failed (${failure?.message}); its segments now come from ${shownUri(toUrl)}",
            )
        }
    }

    /** The location that steering asks for, or DVB's first: by weight, at random, among those of the lowest priority. */
    private fun startOf(set: DashBaseUrls): Int {
        steered(set)?.let { return it }
        if (set.locations.all { it.priority == null && it.weight == null }) return 0
        val lowest = set.locations.minOf { it.priority ?: 1 }
        val candidates = set.locations.withIndex().filter { (it.value.priority ?: 1) == lowest && it.value.serviceLocation !in clones }
        val total = candidates.sumOf { (it.value.weight ?: 1).coerceAtLeast(0).toLong() }
        if (total <= 0) return candidates.first().index
        var pick = random.nextLong(total)
        for (candidate in candidates) {
            pick -= (candidate.value.weight ?: 1).coerceAtLeast(0)
            if (pick < 0) return candidate.index
        }
        return candidates.first().index
    }

    internal companion object {
        private fun sorted(sets: List<DashBaseUrls>): List<DashBaseUrls> =
            sets.sortedByDescending { directory(it.primary).length }

        /**
         * [url] moved from the base [from] to the base [to]: [to] itself for [from] itself, and
         * otherwise what follows the last `/` of [from]'s path put after the last `/` of [to]'s.
         * Null when [url] is not under [from].
         */
        fun moved(url: String, from: String, to: String): String? {
            if (url == from) return to
            val source = directory(from)
            if (!url.startsWith(source)) return null
            return directory(to) + url.substring(source.length)
        }

        /** [base] up to and including the last `/` of its path, with its query and fragment gone. */
        fun directory(base: String): String {
            val bare = base.substringBefore('#').substringBefore('?')
            val pathStart = bare.indexOf("://").let { if (it < 0) 0 else bare.indexOf('/', it + 3) }
            if (pathStart < 0) return "$bare/"
            return bare.substring(0, bare.lastIndexOf('/') + 1)
        }
    }
}
