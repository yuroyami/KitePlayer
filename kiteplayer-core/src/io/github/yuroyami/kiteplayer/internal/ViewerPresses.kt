@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.StepDirection
import io.github.yuroyami.kiteplayer.ViewerRules
import io.github.yuroyami.kiteplayer.ViewerSeeking
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/*
 * What ViewerRules allow, once for everything a viewer presses (#1810).
 */

private val FreeRules = ViewerRules()

/** An item seen up to this far from its end was seen in full: the last sample of a position is a little before it. */
private val EndSlack: Duration = 1.seconds

/** The rules of the item that is open. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerRulesOf(player: PlayerSnapshot): ViewerRules = player.media?.viewerRules ?: FreeRules

/** Whether the viewer may move through the item at all. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerMaySeek(player: PlayerSnapshot): Boolean = player.seekable && viewerRulesOf(player).seeking != ViewerSeeking.Nowhere

/** The last place the viewer may jump to from [now], or null where any place will do. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerReach(player: PlayerSnapshot, progress: Progress, now: Duration): Duration? =
    if (viewerRulesOf(player).seeking == ViewerSeeking.Anywhere) null else maxOf(progress.furthest, now)

/** Where a jump of the viewer from [now] to [to] lands, or null when it may not happen. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerPlace(player: PlayerSnapshot, progress: Progress, now: Duration, to: Duration): Duration? = when {
    viewerRulesOf(player).seeking == ViewerSeeking.Nowhere -> null
    else -> viewerReach(player, progress, now)?.let { minOf(it, to) } ?: to
}

/** Where a step of the viewer of [by] from [now] lands under a rule, or null when it may not happen or moves nothing. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerStep(player: PlayerSnapshot, progress: Progress, now: Duration, by: Duration): Duration? =
    viewerPlace(player, progress, now, (now + by).coerceAtLeast(Duration.ZERO))?.takeIf { it != now }

/** Whether the viewer may leave the item for the next one of the queue. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerMayLeave(player: PlayerSnapshot, progress: Progress): Boolean {
    if (viewerRulesOf(player).seeking == ViewerSeeking.Anywhere) return true
    return when (player.status) {
        PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> true
        PlaybackStatus.Opening -> false
        PlaybackStatus.Playing, PlaybackStatus.Paused, PlaybackStatus.Buffering ->
            player.duration.let { it == null || progress.furthest >= it - EndSlack }
    }
}

/** Whether a previous button may do its work, which starts the item again or opens the one before. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerMayGoBack(player: PlayerSnapshot, progress: Progress): Boolean =
    viewerRulesOf(player).seeking != ViewerSeeking.Nowhere || viewerMayLeave(player, progress)

/** The fastest speed the viewer may choose. */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun viewerTopSpeed(player: PlayerSnapshot): Double = if (viewerRulesOf(player).fasterSpeed) KitePlayer.SPEED_MAX else 1.0

/** The commands of [player] as a viewer may give them. What the rules forbid does nothing. */
@KitePlayerInternalApi
@HiddenFromObjC
public class ViewerPresses(private val player: KitePlayer) {
    private val now get() = player.state.value
    private val progress get() = player.progress.value

    public fun requestSeek(to: Duration, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        player.reportViewerAct()
        player.requestSeek(viewerPlace(now, progress, player.position(), to) ?: return, mode)
    }

    public suspend fun seek(to: Duration) {
        player.reportViewerAct()
        player.seek(viewerPlace(now, progress, player.position(), to) ?: return)
    }

    public fun requestSeekBy(by: Duration) {
        player.reportViewerAct()
        if (viewerRulesOf(now).seeking == ViewerSeeking.Anywhere) return player.requestSeekBy(by)
        player.requestSeek(viewerStep(now, progress, player.position(), by) ?: return, SeekMode.KeyframeThenRefine)
    }

    public suspend fun seekToLiveEdge() {
        player.reportViewerAct()
        val reach = viewerReach(now, progress, player.position())
        val edge = progress.liveWindow?.edge
        if (reach == null || viewerMaySeek(now) && edge != null && edge <= reach) player.seekToLiveEdge()
    }

    public suspend fun stepFrame(direction: StepDirection) {
        player.reportViewerAct()
        if (direction == StepDirection.Forward || viewerRulesOf(now).seeking != ViewerSeeking.Nowhere) player.stepFrame(direction)
    }

    public suspend fun next() {
        player.reportViewerAct()
        if (viewerMayLeave(now, progress)) player.next()
    }

    /** [next] at the end of a countdown, which no viewer pressed. */
    public suspend fun nextByItself() {
        if (viewerMayLeave(now, progress)) player.next()
    }

    public suspend fun previousOrRestart() {
        player.reportViewerAct()
        if (viewerMayGoBack(now, progress)) player.previousOrRestart()
    }

    public fun setSpeed(value: Double) {
        player.reportViewerAct()
        player.chooseSpeed(value.coerceAtMost(viewerTopSpeed(now)))
    }
}
