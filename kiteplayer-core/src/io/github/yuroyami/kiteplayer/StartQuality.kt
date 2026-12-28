package io.github.yuroyami.kiteplayer

/**
 * The quality an adaptive stream from a server starts in (#1694). See [PlayerConfig.startQuality].
 *
 * The player starts with the best quality that the network carries with a third of its speed to spare, and with the lowest one
 * when none fits. It measures the speed while it plays, and keeps it as long as the app runs, one figure for a free
 * network and one for a network that costs by the amount. Every player of the app shares them. Before the first measure
 * there are the figures of [freeBitsPerSecond] and [meteredBitsPerSecond], and then [cautiousBitsPerSecond]. Once a stream that
 * started low has shown what the network carries, the player goes straight to the best quality that fits.
 *
 * It says nothing of a file on the device, of a server on the device itself, or of a variant that [DemuxPolicy.variant] names.
 *
 * To start right in the next run of the app too, store [KitePlayer.measuredStartQuality] and give it back here.
 *
 * @property cautiousBitsPerSecond the speed to go by, in bits per second, while nothing was measured.
 * @property freeBitsPerSecond the speed of a network that costs nothing by the amount, from an earlier run, or null.
 * @property meteredBitsPerSecond the speed of a network that costs by the amount, from an earlier run, or null.
 *
 * @throws IllegalArgumentException when a speed is not positive.
 */
public class StartQuality @Throws(IllegalArgumentException::class) constructor(
    public val cautiousBitsPerSecond: Long = 2_000_000,
    public val freeBitsPerSecond: Long? = null,
    public val meteredBitsPerSecond: Long? = null,
) {
    init {
        for (speed in listOf(cautiousBitsPerSecond, freeBitsPerSecond, meteredBitsPerSecond)) {
            require(speed == null || speed > 0) { "a speed must be positive, was $speed" }
        }
    }

    override fun equals(other: Any?): Boolean = this === other || other is StartQuality &&
        cautiousBitsPerSecond == other.cautiousBitsPerSecond && freeBitsPerSecond == other.freeBitsPerSecond &&
        meteredBitsPerSecond == other.meteredBitsPerSecond

    override fun hashCode(): Int =
        31 * (31 * cautiousBitsPerSecond.hashCode() + freeBitsPerSecond.hashCode()) + meteredBitsPerSecond.hashCode()

    override fun toString(): String =
        "StartQuality(cautiousBitsPerSecond=$cautiousBitsPerSecond, freeBitsPerSecond=$freeBitsPerSecond, meteredBitsPerSecond=$meteredBitsPerSecond)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        cautiousBitsPerSecond: Long = this.cautiousBitsPerSecond,
        freeBitsPerSecond: Long? = this.freeBitsPerSecond,
        meteredBitsPerSecond: Long? = this.meteredBitsPerSecond,
    ): StartQuality = StartQuality(cautiousBitsPerSecond, freeBitsPerSecond, meteredBitsPerSecond)
}
