package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * Chooses the quality of an adaptive stream in place of the player's own rule (#1579), for an app that knows
 * its network, its prices or what the viewer paid for.
 *
 * ```kotlin
 * val config = PlayerConfig(
 *     variantPolicy = VariantPolicy { state ->
 *         val cheap = state.variants.minBy { it.bitrate }
 *         if (onMobileData()) VariantChoice(cheap.index, "mobile data") else state.playerChoice
 *     },
 * )
 * ```
 *
 * The player asks as a stream opens, and about twice a second while it plays. Most streams change variant with no
 * gap. One whose variants differ in codec, sound or segment boundaries opens again for a change, which holds it for
 * a moment and starts with nothing ready, so the player then waits ten seconds before it asks again. It does not ask while a
 * variant that [KitePlayer.selectVariant] or [DemuxPolicy.variant] named plays. Set it with
 * [PlayerConfig.variantPolicy].
 */
public fun interface VariantPolicy {
    /**
     * The variant to play now, one of [VariantState.variants]. Answer [VariantState.playerChoice] to leave it to
     * the player.
     *
     * The player calls this on its own threads, and can call it for the next item while one plays, so it must
     * answer at once. One that throws, or names a variant that is not offered, gets the player's own choice, and
     * the player warns [PlaybackWarning.CommandRefused] once.
     */
    public fun choose(state: VariantState): VariantChoice
}

/** The answer of a [VariantPolicy]. */
public class VariantChoice(
    /** The [StreamVariant.index] of the variant to play. */
    public val variant: Int,
    /** Why, for [KiteTrace] and for [PlaybackWarning.VariantLowered], or null. */
    public val reason: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is VariantChoice && variant == other.variant && reason == other.reason

    override fun hashCode(): Int = 31 * variant + reason.hashCode()

    override fun toString(): String = "VariantChoice(variant=$variant, reason=$reason)"
}

/** What a [VariantPolicy] chooses by. */
public class VariantState(
    /**
     * The variants to choose from: those this device decodes, within the bitrate and height limits of the item
     * and the player. One that could not be opened is missing for a minute, and one of sound alone while a picture
     * is shown.
     */
    public val variants: List<StreamVariant>,
    /** What the player's own rule answers now, which is the variant that plays when it wants no change. */
    public val playerChoice: VariantChoice,
    /** The variant that plays, or null as the stream opens. */
    public val current: StreamVariant? = null,
    /**
     * The speed that the last downloads reached, in bits per second, or null while nothing is measured. As a
     * stream opens, it is the last speed this player measured, in an earlier item too.
     */
    public val networkBitsPerSecond: Long? = null,
    /** How much media is ready to play past the position. */
    public val bufferedAhead: Duration = Duration.ZERO,
    /** The playback speed, 1 for normal. At 2 the stream uses twice its bitrate. */
    public val speed: Double = 1.0,
    /** The size of the view that the picture is drawn into, in pixels, or null when there is none or it is not known. */
    public val viewSize: VideoSize? = null,
    /** The pictures dropped in the last ten seconds because the device was too slow for them. */
    public val droppedPictures: Int = 0,
    /** Whether the picture is shown. False while [KitePlayer.setVideoEnabled] turned it off. */
    public val showsPicture: Boolean = true,
) {
    /** [bufferedAhead] in milliseconds. For Java, which cannot read a [Duration]. */
    public val bufferedAheadMillis: Long get() = bufferedAhead.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is VariantState &&
        variants == other.variants && playerChoice == other.playerChoice && current == other.current &&
        networkBitsPerSecond == other.networkBitsPerSecond && bufferedAhead == other.bufferedAhead &&
        speed == other.speed && viewSize == other.viewSize && droppedPictures == other.droppedPictures &&
        showsPicture == other.showsPicture

    override fun hashCode(): Int {
        var result = variants.hashCode()
        result = 31 * result + playerChoice.hashCode()
        result = 31 * result + current.hashCode()
        result = 31 * result + networkBitsPerSecond.hashCode()
        result = 31 * result + bufferedAhead.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + viewSize.hashCode()
        result = 31 * result + droppedPictures
        result = 31 * result + showsPicture.hashCode()
        return result
    }

    override fun toString(): String =
        "VariantState(variants=$variants, playerChoice=$playerChoice, current=$current, " +
            "networkBitsPerSecond=$networkBitsPerSecond, bufferedAhead=$bufferedAhead, speed=$speed, " +
            "viewSize=$viewSize, droppedPictures=$droppedPictures, showsPicture=$showsPicture)"
}
