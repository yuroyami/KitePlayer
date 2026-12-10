package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * An HLS interstitial asset that plays now in place of the main content (#1010).
 *
 * An interstitial is an [HlsDateRange] of the class `com.apple.hls.interstitial`. It asks the
 * player to play another asset, usually an advertisement, at its place in the main content, and
 * names that asset with `X-ASSET-URI`, or a list of assets with `X-ASSET-LIST`. The player plays
 * each asset in turn and then returns to the main content, as `docs/interstitials.md` describes.
 *
 * [KitePlayer.interstitial] holds the asset that plays, and is null at all other times.
 * [PlayerEvent.InterstitialStarted] and [PlayerEvent.InterstitialEnded] mark its start and its end.
 * An application hides its seek bar while one plays, or draws [position] against [duration] in its
 * place.
 *
 * @property dateRange the date range that asked for the asset, as [KitePlayer.timedEvents] lists it.
 * @property assetUri the address of the asset that plays, resolved against the media playlist's.
 * @property assetIndex the asset's place in the interstitial's list, from 0. An `X-ASSET-URI`
 *   interstitial has one asset.
 * @property assetCount how many assets the interstitial plays.
 * @property duration the asset's length, as it states it or as the asset list gives it, or null
 *   while it is unknown.
 * @property position how far the asset has played, from its start. It moves at
 *   [PlayerConfig.progressInterval], as [KitePlayer.position] does.
 * @property skippable true when [KitePlayer.skipInterstitial] and a seek may end the asset early,
 *   which is when the date range's `X-RESTRICT` does not name `SKIP`.
 */
public class InterstitialPlayback(
    public val dateRange: HlsDateRange,
    public val assetUri: String,
    public val assetIndex: Int,
    public val assetCount: Int,
    public val duration: Duration?,
    public val position: Duration,
    public val skippable: Boolean,
) {
    /** [position] in milliseconds. For Java, which cannot read a [Duration]. */
    public val positionMillis: Long get() = position.inWholeMilliseconds

    /** [duration] in milliseconds, or -1 when it is unknown. For Java. */
    public val durationMillis: Long get() = duration?.inWholeMilliseconds ?: -1L

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InterstitialPlayback) return false
        return dateRange == other.dateRange &&
            assetUri == other.assetUri &&
            assetIndex == other.assetIndex &&
            assetCount == other.assetCount &&
            duration == other.duration &&
            position == other.position &&
            skippable == other.skippable
    }

    override fun hashCode(): Int {
        var result = dateRange.hashCode()
        result = 31 * result + assetUri.hashCode()
        result = 31 * result + assetIndex
        result = 31 * result + assetCount
        result = 31 * result + duration.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + skippable.hashCode()
        return result
    }

    override fun toString(): String =
        "InterstitialPlayback(dateRange=$dateRange, assetUri=$assetUri, assetIndex=$assetIndex, " +
            "assetCount=$assetCount, duration=$duration, position=$position, skippable=$skippable)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        dateRange: HlsDateRange = this.dateRange,
        assetUri: String = this.assetUri,
        assetIndex: Int = this.assetIndex,
        assetCount: Int = this.assetCount,
        duration: Duration? = this.duration,
        position: Duration = this.position,
        skippable: Boolean = this.skippable,
    ): InterstitialPlayback = InterstitialPlayback(
        dateRange = dateRange,
        assetUri = assetUri,
        assetIndex = assetIndex,
        assetCount = assetCount,
        duration = duration,
        position = position,
        skippable = skippable,
    )

    public companion object {
        /** The `CLASS` of an [HlsDateRange] that is an interstitial. */
        public const val CLASS: String = "com.apple.hls.interstitial"
    }
}

/** Why an interstitial asset stopped playing. See [PlayerEvent.InterstitialEnded]. */
public enum class InterstitialEnd {
    /** The asset played to its end, or to the interstitial's `X-PLAYOUT-LIMIT`. */
    Finished,

    /** [KitePlayer.skipInterstitial] ended it. */
    Skipped,

    /** A seek ended it, and the main content plays from the seek's target. */
    Sought,

    /** The asset, or the asset list that names it, could not be opened or played. */
    Failed,

    /** `stop`, `open`, `openQueue`, `next` or `previous` ended it together with the main content. */
    Stopped,
}
