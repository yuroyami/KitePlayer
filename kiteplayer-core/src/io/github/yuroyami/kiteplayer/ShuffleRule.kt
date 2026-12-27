package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.chanceOrder
import io.github.yuroyami.kiteplayer.internal.spreadOut
import kotlin.random.Random

/**
 * Makes the order of a shuffled queue (#1724). Set it with [QueueConfig.shuffleRule], or give one order of
 * your own with [KitePlayer.setQueueOrder].
 *
 * ```kotlin
 * val player = KitePlayer { queue { shuffleRule = ShuffleRule.SpreadArtists } }
 * player.setShuffle(true)
 * ```
 *
 * The player asks for an order when shuffle goes on, when a queue opens with shuffle on, and for each new lap with
 * [QueueConfig.reshuffleEachLap]. An item that is added later joins at a random place that is still to come,
 * whatever the rule.
 */
public fun interface ShuffleRule {
    /**
     * The positions of [items] in the order to play them, each one once.
     *
     * [current] is the position of the item that plays. It is first in the order, and with [newLap] it has just ended
     * the lap before, and any other item can be first. The player puts it in its place when the answer does not.
     * [random] is the shuffle's own source, so an order that draws from it alone repeats with the seed of
     * [KitePlayer.setShuffle].
     *
     * It is called on the thread that runs the player, so it must be quick and must not wait. When it throws, or its
     * answer is no such order, [Chance] makes the order.
     */
    public fun order(items: List<MediaItem>, current: Int, newLap: Boolean, random: Random): List<Int>

    /** The rules that come with the player. */
    public companion object {
        /** Plain chance, the default: every order is as likely as every other one. */
        public val Chance: ShuffleRule = NamedRule("Chance") { items, current, newLap, random -> chanceOrder(items.size, current, newLap, random) }

        /**
         * Chance that spreads the items of one [MediaItem.artist] over the queue, and the items of one
         * [MediaItem.album] within them. Two items of one artist never follow each other when the queue allows it.
         *
         * The artists are the ones that the items name, compared without regard to case. The player does not read the
         * files ahead for them. An item without an artist goes by its album, and one with neither stands for itself.
         */
        public val SpreadArtists: ShuffleRule = NamedRule("SpreadArtists", ::spreadOut)
    }
}

/** A rule whose text says which one it is, for the log and the text of a config. */
private class NamedRule(private val name: String, rule: ShuffleRule) : ShuffleRule by rule {
    override fun toString(): String = name
}
