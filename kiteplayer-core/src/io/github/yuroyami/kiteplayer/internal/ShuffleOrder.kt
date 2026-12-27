package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.ShuffleRule
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * The order [rule] makes, or the one of plain chance when its answer names a position twice or not at all. The item
 * at [current] stands first, or with [newLap] anywhere else than first (#1724).
 */
internal fun shuffledOrder(rule: ShuffleRule, items: List<MediaItem>, current: Int, newLap: Boolean, random: Random): List<Int> {
    fun isOrder(answer: List<Int>): Boolean {
        val seen = BooleanArray(items.size)
        return answer.size == items.size && answer.all { it in seen.indices && !seen[it].also { _ -> seen[it] = true } }
    }
    val answer = try {
        rule.order(items, current, newLap, random).toList().takeIf(::isOrder)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
    val order = (answer ?: chanceOrder(items.size, current, newLap, random)).toMutableList()
    if (!newLap) {
        if (order.first() != current) {
            order.remove(current)
            order.add(0, current)
        }
    } else if (order.size > 1 && order.first() == current) {
        val other = random.nextInt(1, order.size)
        order[0] = order[other].also { order[other] = order[0] }
    }
    return order
}

/** The order of [ShuffleRule.Chance]. A seed draws what it drew before there were rules, so do not change how it draws. */
internal fun chanceOrder(size: Int, current: Int, newLap: Boolean, random: Random): List<Int> =
    if (newLap) (0 until size).shuffled(random) else listOf(current) + (0 until size).filter { it != current }.shuffled(random)

/** The order of [ShuffleRule.SpreadArtists]. */
internal fun spreadOut(items: List<MediaItem>, current: Int, newLap: Boolean, random: Random): List<Int> {
    fun name(text: String?): String? = text?.trim()?.lowercase()?.ifEmpty { null }
    val album = Array(items.size) { at -> name(items[at].album)?.let { "album $it" } ?: "item $at" }
    val artist = Array(items.size) { at -> name(items[at].artist)?.let { "artist $it" } ?: album[at] }
    val left = items.indices.filter { newLap || it != current }
    // One artist's songs, their albums spread in the same way.
    val songs = left.groupBy { artist[it] }.mapValues { (_, own) ->
        val order = spread(own.groupBy { album[it] }.mapValues { (_, tracks) -> tracks.shuffled(random) }, null, random)
        // The song that ended the last lap does not begin this one.
        if (newLap && order.size > 1 && order.first() == current) order.drop(1).toMutableList().apply { add(1, current) } else order
    }
    val order = spread(songs, artist[current], random)
    return if (newLap) order else listOf(current) + order
}

/**
 * The members of [groups] in one row. Each group is spread evenly over it from a random start, and two members of one
 * group stand side by side only when there is no other way. [before] is the group of what comes ahead of the row.
 */
private fun spread(groups: Map<String, List<Int>>, before: String?, random: Random): List<Int> {
    class Member(val at: Int, val group: Int, val place: Double)
    val names = groups.keys.toList()
    val left = IntArray(names.size) { groups.getValue(names[it]).size }
    val row = names.flatMapIndexed { group, name ->
        val start = random.nextDouble()
        groups.getValue(name).mapIndexed { index, at -> Member(at, group, (start + index) / left[group]) }
    }.sortedBy { it.place }
    // The row as a chain, so that taking one out of the middle moves nothing. The last index is its head.
    val after = IntArray(row.size + 1) { it + 1 }
    after[row.size] = 0
    // How many groups have each count of members left, for the largest one.
    val sizes = IntArray(row.size + 1)
    left.forEach { sizes[it]++ }
    var largest = left.maxOrNull() ?: 0
    var last = before?.let(names::indexOf) ?: -1
    // A row that cannot avoid the group ahead of it had better avoid a pair within itself.
    if (last >= 0 && 2 * left[last] > row.size) last = -1
    val order = ArrayList<Int>(row.size)
    repeat(row.size) {
        // A group with more than half of what is left has to come now, or two of its members meet later.
        val due = 2 * largest > row.size - order.size
        fun find(fits: (Member) -> Boolean): Int {
            var from = row.size
            while (after[from] < row.size) {
                if (fits(row[after[from]])) return from
                from = after[from]
            }
            return -1
        }
        var from = if (due) find { left[it.group] == largest && it.group != last } else -1
        if (from < 0) from = find { it.group != last }
        if (from < 0) from = row.size
        val taken = row[after[from]]
        after[from] = after[after[from]]
        order += taken.at
        last = taken.group
        sizes[left[last]]--
        left[last]--
        sizes[left[last]]++
        while (largest > 0 && sizes[largest] == 0) largest--
    }
    return order
}
