@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerMaySeek
import io.github.yuroyami.kiteplayer.internal.viewerReach
import kotlin.math.ceil
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

/** What the button that skips something offers now (#1620). */
@KitePlayerInternalApi
@HiddenFromObjC
public sealed interface SkipOffer {
    /** To end the ad that plays. */
    public data object Ad : SkipOffer

    /** To open the next item, in the credits at the end of this one. */
    public data object NextItem : SkipOffer

    /** To say that somebody still watches (#1790). */
    public data object StillWatching : SkipOffer

    /** To go to the end of a chapter of the kind [type]. */
    public class Section(public val type: ChapterSkipType, public val start: Duration, public val end: Duration) : SkipOffer {
        override fun equals(other: Any?): Boolean = other is Section && type == other.type && start == other.start && end == other.end
        override fun hashCode(): Int = 31 * (31 * type.hashCode() + start.hashCode()) + end.hashCode()
        override fun toString(): String = "Section(type=$type, start=$start, end=$end)"
    }
}

/** A chapter with less than this left has no button, which would go away under the finger. */
private val LeastToSkip: Duration = 1.seconds

/** What [player] at [position] offers to skip, while the ad [ad] plays or none does. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun skipOfferAt(player: PlayerSnapshot, position: Duration, ad: InterstitialPlayback?, progress: Progress = Progress()): SkipOffer? {
    when (player.status) {
        PlaybackStatus.Playing, PlaybackStatus.Paused, PlaybackStatus.Buffering -> Unit
        PlaybackStatus.Idle, PlaybackStatus.Opening, PlaybackStatus.Ended, PlaybackStatus.Failed -> return null
    }
    if (player.asksViewer) return SkipOffer.StillWatching
    // The chapters stand still while an ad plays in their place.
    if (ad != null) return if (ad.skippable) SkipOffer.Ad else null
    val at = player.chapters.indexOfLast { it.start <= position }
    val chapter = player.chapters.getOrNull(at) ?: return null
    val type = chapter.skipType ?: return null
    val end = chapter.end ?: player.chapters.getOrNull(at + 1)?.start ?: player.duration ?: return null
    if (end - position < LeastToSkip) return null
    if (type == ChapterSkipType.EndCredits && queueStep(player, 1)) return if (viewerMayLeave(player, progress)) SkipOffer.NextItem else null
    // There is nothing behind the credits of the last item but its end.
    val rest = player.duration?.let { it - end }
    if (type == ChapterSkipType.EndCredits && rest != null && rest < LeastToSkip) return null
    val reach = viewerReach(player, progress, position)
    return if (viewerMaySeek(player) && (reach == null || end <= reach)) SkipOffer.Section(type, chapter.start, end) else null
}

/**
 * The offer of the moment and the countdown to the next item. The countdown runs with the film: it waits while the
 * film is paused, and starts again when the viewer goes back.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class SkipState {
    public var offer: SkipOffer? = null
        private set

    /** The seconds until the next item opens by itself, or null while nothing counts. */
    public var secondsLeft: Int? = null
        private set
    private var countsFrom: Duration? = null
    private var stopped = false

    /** Follows the player. True once, when the countdown of [options] ran out and the next item is to open. */
    public fun update(player: PlayerSnapshot, position: Duration, ad: InterstitialPlayback?, options: PlayerControlsOptions, progress: Progress = Progress()): Boolean {
        val now = skipOfferAt(player, position, ad, progress)?.takeIf { options.showsSkipButton || it == SkipOffer.StillWatching }
        if (now != offer) {
            offer = now
            countsFrom = null
            stopped = false
        }
        val countdown = options.nextCountdown
        if (now != SkipOffer.NextItem || countdown == null || stopped) {
            secondsLeft = null
            return false
        }
        val from = countsFrom?.takeIf { it <= position } ?: position
        countsFrom = from
        val left = from + countdown - position
        secondsLeft = ceil(left.toDouble(DurationUnit.SECONDS)).toInt().coerceAtLeast(0)
        if (left > Duration.ZERO) return false
        stop()
        return true
    }

    /** The viewer stays: nothing opens by itself until the button went away and came back. */
    public fun stop() {
        stopped = true
        secondsLeft = null
    }

    /** What stands on the button, or null for no button. */
    public fun text(words: PlayerControlsStrings): String? = when (val now = offer) {
        null -> null
        SkipOffer.Ad -> words.skipAd
        SkipOffer.StillWatching -> words.stillWatching
        SkipOffer.NextItem -> secondsLeft?.let(words.nextIn) ?: words.playNext
        is SkipOffer.Section -> words.skipSection(now.type)
    }
}

internal fun skipText(type: ChapterSkipType): String = when (type) {
    ChapterSkipType.OpeningCredits -> "Skip intro"
    ChapterSkipType.EndCredits -> "Skip credits"
    ChapterSkipType.Recap -> "Skip recap"
    ChapterSkipType.NextPreview, ChapterSkipType.Preview -> "Skip preview"
    ChapterSkipType.Advertisement -> "Skip ad"
    ChapterSkipType.Intermission -> "Skip intermission"
}
