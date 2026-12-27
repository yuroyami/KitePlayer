package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.redactUri
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Media that plays in the middle of a [MediaItem], such as an advertisement (#1296).
 *
 * ```kotlin
 * MediaItem(
 *     uri = film,
 *     interstitials = listOf(Interstitial(at = 20.minutes, assets = listOf(MediaItem(ad)))),
 * )
 * ```
 *
 * The item stops at [at], each asset plays in turn, and the item goes on. The item, its duration, its
 * tags and its place in the queue stay those of the item all along. It plays as an interstitial of
 * an HLS playlist does, and `docs/interstitials.md` says how. [PlayerConfig.interstitials] false
 * plays neither kind.
 *
 * @property at where the item stops, in the item's time. Zero or less plays the assets before the
 *   item starts, wherever it starts, and a position at or past the item's end plays them after it.
 *   [Duration.INFINITE] does so for an item of any length. An item plays one interstitial before it
 *   and one after it, and one at each position, so give several assets to one interstitial instead.
 * @property assets what plays there, in turn. Each one opens with its own headers, reader and
 *   options. The interstitials of an asset do not play.
 * @property skippable true when [KitePlayer.skipInterstitial] and a seek may end the assets early.
 *   False refuses both, plays the assets no faster than normal, and makes a seek that jumps over
 *   [at] play them first.
 * @property once true when the assets play only the first time playback reaches [at] after an open.
 *   False plays them again after a seek back.
 * @property resumeOffset where the item goes on, counted from [at]. Zero, the default, goes on where
 *   it stopped. Null goes on as far past [at] as the assets played, which keeps a live stream at the
 *   place it would have reached.
 * @property playoutLimit the most time the assets play in all, or null for no limit.
 * @property skipAfter how much of each asset plays before it may be ended early, for a [skippable] one. Until then
 *   it is as one that cannot be skipped. Above zero, the assets play no faster than normal, and a seek that jumps
 *   over [at] plays them first (#1594).
 * @property links the address that a click on the picture of each asset opens, in the order of [assets], or null for
 *   an asset without one. It may be shorter than [assets]. The player opens nothing itself:
 *   [InterstitialPlayback.link] has the one of the asset that plays.
 * @property assetSkipAfter as [skipAfter], for each asset by its own, in the order of [assets]. [Duration.INFINITE] is
 *   for an asset that may never be ended early, and a seek waits until the last such asset has played. An asset past
 *   the end of the list goes by [skipAfter]. The breaks of an ad server need it, where each ad has a rule of its own
 *   (#1593).
 *
 * @throws IllegalArgumentException when [assets] is empty, when [resumeOffset], [playoutLimit] or [skipAfter]
 *         is negative or not finite, when an [assetSkipAfter] is negative, or when there are more [links] or
 *         [assetSkipAfter] than [assets].
 */
public class Interstitial @Throws(IllegalArgumentException::class) constructor(
    public val at: Duration,
    public val assets: List<MediaItem>,
    public val skippable: Boolean = true,
    public val once: Boolean = false,
    public val resumeOffset: Duration? = Duration.ZERO,
    public val playoutLimit: Duration? = null,
    public val skipAfter: Duration = Duration.ZERO,
    public val links: List<String?> = emptyList(),
    public val assetSkipAfter: List<Duration> = emptyList(),
) {
    init {
        require(assets.isNotEmpty()) { "an interstitial needs an asset to play" }
        require(resumeOffset == null || (resumeOffset.isFinite() && resumeOffset >= Duration.ZERO)) {
            "an interstitial must resume at or after its place, was $resumeOffset"
        }
        require(playoutLimit == null || (playoutLimit.isFinite() && playoutLimit >= Duration.ZERO)) {
            "a playout limit must be finite and not negative, was $playoutLimit"
        }
        require(skipAfter.isFinite() && skipAfter >= Duration.ZERO) { "a skip must become possible at a finite time that is not negative, was $skipAfter" }
        require(links.size <= assets.size) { "an interstitial of ${assets.size} assets has ${links.size} links" }
        require(assetSkipAfter.size <= assets.size) { "an interstitial of ${assets.size} assets has ${assetSkipAfter.size} skip times" }
        require(assetSkipAfter.all { it >= Duration.ZERO }) { "a skip time is not negative, was $assetSkipAfter" }
    }

    /** [at] in milliseconds, or [Long.MAX_VALUE] for one that plays at the end. For Java, which cannot read a [Duration]. */
    public val atMillis: Long get() = at.inWholeMilliseconds

    /** [resumeOffset] in milliseconds. For Java, which cannot read a [Duration]. */
    public val resumeOffsetMillis: Long? get() = resumeOffset?.inWholeMilliseconds

    /** [playoutLimit] in milliseconds. For Java, which cannot read a [Duration]. */
    public val playoutLimitMillis: Long? get() = playoutLimit?.inWholeMilliseconds

    /** [skipAfter] in milliseconds. For Java, which cannot read a [Duration]. */
    public val skipAfterMillis: Long get() = skipAfter.inWholeMilliseconds

    /** [assetSkipAfter] in milliseconds, with [Long.MAX_VALUE] for never. For Java, which cannot read a [Duration]. */
    public val assetSkipAfterMillis: List<Long> get() = assetSkipAfter.map { it.inWholeMilliseconds }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Interstitial) return false
        return at == other.at &&
            assets == other.assets &&
            skippable == other.skippable &&
            once == other.once &&
            resumeOffset == other.resumeOffset &&
            playoutLimit == other.playoutLimit &&
            skipAfter == other.skipAfter &&
            links == other.links &&
            assetSkipAfter == other.assetSkipAfter
    }

    override fun hashCode(): Int {
        var result = at.hashCode()
        result = 31 * result + assets.hashCode()
        result = 31 * result + skippable.hashCode()
        result = 31 * result + once.hashCode()
        result = 31 * result + resumeOffset.hashCode()
        result = 31 * result + playoutLimit.hashCode()
        result = 31 * result + skipAfter.hashCode()
        result = 31 * result + links.hashCode()
        result = 31 * result + assetSkipAfter.hashCode()
        return result
    }

    override fun toString(): String =
        "Interstitial(at=$at, assets=$assets, skippable=$skippable, once=$once, " +
            "resumeOffset=$resumeOffset, playoutLimit=$playoutLimit, skipAfter=$skipAfter, links=${links.map { it?.let(::redactUri) }}, assetSkipAfter=$assetSkipAfter)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        at: Duration = this.at,
        assets: List<MediaItem> = this.assets,
        skippable: Boolean = this.skippable,
        once: Boolean = this.once,
        resumeOffset: Duration? = this.resumeOffset,
        playoutLimit: Duration? = this.playoutLimit,
        skipAfter: Duration = this.skipAfter,
        links: List<String?> = this.links,
        assetSkipAfter: List<Duration> = this.assetSkipAfter,
    ): Interstitial = Interstitial(at, assets, skippable, once, resumeOffset, playoutLimit, skipAfter, links, assetSkipAfter)

    public companion object {
        /**
         * An interstitial at [atMillis] of the item, or after it for [Long.MAX_VALUE]. For Java,
         * which cannot make a [Duration].
         */
        @kotlin.jvm.JvmStatic
        @kotlin.jvm.JvmOverloads
        @Throws(IllegalArgumentException::class)
        public fun ofMillis(
            atMillis: Long,
            assets: List<MediaItem>,
            skippable: Boolean = true,
            once: Boolean = false,
            resumeOffsetMillis: Long? = 0L,
            playoutLimitMillis: Long? = null,
            skipAfterMillis: Long = 0L,
            links: List<String?> = emptyList(),
            assetSkipAfterMillis: List<Long> = emptyList(),
        ): Interstitial = Interstitial(
            if (atMillis == Long.MAX_VALUE) Duration.INFINITE else atMillis.milliseconds, assets, skippable, once,
            resumeOffsetMillis?.milliseconds, playoutLimitMillis?.milliseconds, skipAfterMillis.milliseconds, links,
            assetSkipAfterMillis.map { it.milliseconds },
        )
    }
}

/**
 * An interstitial asset that plays now in place of the main content (#1010).
 *
 * An interstitial asks the player to play another asset, usually an advertisement, at its place in
 * the main content. It comes from the application, as an [Interstitial] of the item, or from an HLS
 * playlist, as an [HlsDateRange] of the class `com.apple.hls.interstitial`, which names its asset
 * with `X-ASSET-URI`, or a list of assets with `X-ASSET-LIST`. The player plays each asset in turn
 * and then returns to the main content, as `docs/interstitials.md` describes.
 *
 * [KitePlayer.interstitial] holds the asset that plays, and is null at all other times.
 * [PlayerEvent.InterstitialStarted] and [PlayerEvent.InterstitialEnded] mark its start and its end.
 * An application hides its seek bar while one plays, or draws [position] against [duration] in its
 * place.
 *
 * @property dateRange the date range that asked for the asset, as [KitePlayer.timedEvents] lists it,
 *   or null when the application asked for it.
 * @property assetUri the address of the asset that plays, resolved against the media playlist's
 *   when a date range named it.
 * @property assetIndex the asset's place in the interstitial's list, from 0. An `X-ASSET-URI`
 *   interstitial has one asset.
 * @property assetCount how many assets the interstitial plays.
 * @property duration the asset's length, as it states it or as the asset list gives it, or null
 *   while it is unknown.
 * @property position how far the asset has played, from its start. It moves at
 *   [PlayerConfig.progressInterval], as [KitePlayer.position] does.
 * @property skippable true when [KitePlayer.skipInterstitial] and a seek may end the asset early now,
 *   which is when [Interstitial.skippable] is true and [Interstitial.skipAfter] or its own
 *   [Interstitial.assetSkipAfter] has played, or the date range's
 *   `X-RESTRICT` does not name `SKIP`. A seek is still refused while a later asset may never be skipped.
 * @property interstitial the interstitial of [MediaItem.interstitials] that asked for the asset, or
 *   null when a playlist asked for it.
 * @property skippableFrom the [position] from which the asset may be ended early, zero when it may be at once, or null
 *   when it never may. A skip button can count down to it.
 * @property link the address that a click on the picture opens, from [Interstitial.links], or null.
 */
public class InterstitialPlayback(
    public val dateRange: HlsDateRange?,
    public val assetUri: String,
    public val assetIndex: Int,
    public val assetCount: Int,
    public val duration: Duration?,
    public val position: Duration,
    public val skippable: Boolean,
    public val interstitial: Interstitial? = null,
    public val skippableFrom: Duration? = if (skippable) Duration.ZERO else null,
    public val link: String? = null,
) {
    /** [position] in milliseconds. For Java, which cannot read a [Duration]. */
    public val positionMillis: Long get() = position.inWholeMilliseconds

    /** [duration] in milliseconds, or -1 when it is unknown. For Java. */
    public val durationMillis: Long get() = duration?.inWholeMilliseconds ?: -1L

    /** [skippableFrom] in milliseconds, or -1 when the asset may never be ended early. For Java. */
    public val skippableFromMillis: Long get() = skippableFrom?.inWholeMilliseconds ?: -1L

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is InterstitialPlayback) return false
        return dateRange == other.dateRange &&
            assetUri == other.assetUri &&
            assetIndex == other.assetIndex &&
            assetCount == other.assetCount &&
            duration == other.duration &&
            position == other.position &&
            skippable == other.skippable &&
            interstitial == other.interstitial &&
            skippableFrom == other.skippableFrom &&
            link == other.link
    }

    override fun hashCode(): Int {
        var result = dateRange.hashCode()
        result = 31 * result + assetUri.hashCode()
        result = 31 * result + assetIndex
        result = 31 * result + assetCount
        result = 31 * result + duration.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + skippable.hashCode()
        result = 31 * result + interstitial.hashCode()
        result = 31 * result + skippableFrom.hashCode()
        result = 31 * result + link.hashCode()
        return result
    }

    override fun toString(): String =
        "InterstitialPlayback(dateRange=$dateRange, assetUri=${redactUri(assetUri)}, assetIndex=$assetIndex, " +
            "assetCount=$assetCount, duration=$duration, position=$position, skippable=$skippable, interstitial=$interstitial, " +
            "skippableFrom=$skippableFrom, link=${link?.let(::redactUri)})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        dateRange: HlsDateRange? = this.dateRange,
        assetUri: String = this.assetUri,
        assetIndex: Int = this.assetIndex,
        assetCount: Int = this.assetCount,
        duration: Duration? = this.duration,
        position: Duration = this.position,
        skippable: Boolean = this.skippable,
        interstitial: Interstitial? = this.interstitial,
        skippableFrom: Duration? = this.skippableFrom,
        link: String? = this.link,
    ): InterstitialPlayback = InterstitialPlayback(
        dateRange = dateRange,
        assetUri = assetUri,
        assetIndex = assetIndex,
        assetCount = assetCount,
        duration = duration,
        position = position,
        skippable = skippable,
        interstitial = interstitial,
        skippableFrom = skippableFrom,
        link = link,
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
