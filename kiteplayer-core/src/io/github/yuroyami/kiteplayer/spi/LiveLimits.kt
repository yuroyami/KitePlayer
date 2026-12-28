package io.github.yuroyami.kiteplayer.spi

import kotlin.time.Duration

/**
 * How near to the live edge and how far from it a stream asks to be played, and how fast a player may play to stay
 * there (#1582). See [PlayerMediaSource.liveLimits]. Each value is null when the stream does not say.
 */
public class LiveLimits(
    /** Nearer to the edge than this, the player plays slower until it is this far back. */
    public val minDelay: Duration? = null,
    /** Further behind than this, the player jumps to [PlayerMediaSource.liveHoldBack]. */
    public val maxDelay: Duration? = null,
    /** The slowest speed that the player may use for it. */
    public val minSpeed: Double? = null,
    /** The fastest speed that the player may use to catch up. */
    public val maxSpeed: Double? = null,
) {
    /** [minDelay] in milliseconds, or null. For Java, which cannot read a [Duration]. */
    public val minDelayMillis: Long? get() = minDelay?.inWholeMilliseconds

    /** [maxDelay] in milliseconds, or null. For Java, which cannot read a [Duration]. */
    public val maxDelayMillis: Long? get() = maxDelay?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean =
        this === other || other is LiveLimits && minDelay == other.minDelay && maxDelay == other.maxDelay &&
            minSpeed == other.minSpeed && maxSpeed == other.maxSpeed

    override fun hashCode(): Int {
        var result = minDelay.hashCode()
        result = 31 * result + maxDelay.hashCode()
        result = 31 * result + minSpeed.hashCode()
        return 31 * result + maxSpeed.hashCode()
    }

    override fun toString(): String =
        "LiveLimits(minDelay=$minDelay, maxDelay=$maxDelay, minSpeed=$minSpeed, maxSpeed=$maxSpeed)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        minDelay: Duration? = this.minDelay,
        maxDelay: Duration? = this.maxDelay,
        minSpeed: Double? = this.minSpeed,
        maxSpeed: Double? = this.maxSpeed,
    ): LiveLimits = LiveLimits(minDelay, maxDelay, minSpeed, maxSpeed)
}
