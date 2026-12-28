package io.github.yuroyami.kiteplayer

import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What the player holds back on a network that costs by the amount, such as a mobile one (#1541). See
 * [PlayerConfig.meteredLimits].
 *
 * The system says what such a network is: a metered one on Android, an expensive or a constrained path on Apple platforms, which is
 * the Low Data Mode of an iPhone, and a mobile connection or the data saver in a browser that tells it. On the desktop
 * nothing tells it, so there an app gives a [NetworkRecovery.status] of its own with [NetworkStatus.isMetered].
 *
 * The player looks at the network every two seconds and follows a change while it plays. The limits of the item and of the player stay, and
 * the stricter one counts. A quality that the viewer selected plays on.
 *
 * @property maxBitrate the highest bitrate, in bits per second, of the variant the player chooses, or null for no limit.
 * @property maxVideoHeight the tallest picture, in pixels, of the variant the player chooses, or null for no limit.
 * @property readAhead how much media is read ahead at most, so that a viewer who leaves has paid for less, or null for
 *   [BufferPolicy.totalDuration]. It is at least [BufferPolicy.softTarget].
 * @property preloadNext whether the next item of the queue is loaded before the present one ends. False saves its data when the
 *   viewer leaves before, and there is a gap between two items from the network then.
 *
 * @throws IllegalArgumentException when a limit is not positive.
 */
public class MeteredLimits @Throws(IllegalArgumentException::class) constructor(
    public val maxBitrate: Long? = null,
    public val maxVideoHeight: Int? = null,
    public val readAhead: Duration? = null,
    public val preloadNext: Boolean = true,
) {
    init {
        checkVariantLimits(maxBitrate, maxVideoHeight)
        require(readAhead == null || readAhead > Duration.ZERO) { "readAhead must be positive, was $readAhead" }
    }

    /** [readAhead] in milliseconds. For Java, which cannot read a [Duration] (#1241). */
    public val readAheadMillis: Long? get() = readAhead?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is MeteredLimits &&
        maxBitrate == other.maxBitrate && maxVideoHeight == other.maxVideoHeight &&
        readAhead == other.readAhead && preloadNext == other.preloadNext

    override fun hashCode(): Int =
        31 * (31 * (31 * maxBitrate.hashCode() + maxVideoHeight.hashCode()) + readAhead.hashCode()) + preloadNext.hashCode()

    override fun toString(): String =
        "MeteredLimits(maxBitrate=$maxBitrate, maxVideoHeight=$maxVideoHeight, readAhead=$readAhead, preloadNext=$preloadNext)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        maxBitrate: Long? = this.maxBitrate,
        maxVideoHeight: Int? = this.maxVideoHeight,
        readAhead: Duration? = this.readAhead,
        preloadNext: Boolean = this.preloadNext,
    ): MeteredLimits = MeteredLimits(maxBitrate, maxVideoHeight, readAhead, preloadNext)

    public companion object {
        /** Limits with the read-ahead in milliseconds. For Java, which cannot make a [Duration]. */
        @JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(maxBitrate: Long?, maxVideoHeight: Int?, readAheadMillis: Long?, preloadNext: Boolean): MeteredLimits =
            MeteredLimits(maxBitrate, maxVideoHeight, readAheadMillis?.milliseconds, preloadNext)
    }
}
