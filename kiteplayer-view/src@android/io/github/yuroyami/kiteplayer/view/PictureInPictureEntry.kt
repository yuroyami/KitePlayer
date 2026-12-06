package io.github.yuroyami.kiteplayer.view

import android.app.Activity
import android.app.PictureInPictureParams
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Enters picture in picture with this view's own parameters.
 *
 * The Activity still owns its manifest entry and the viewer still owns the per-app permission, so
 * false means the OS refused rather than that something broke.
 */
public fun KitePlayerView.enterPictureInPicture(activity: Activity): Boolean =
    activity.enterPictureInPictureMode(pictureInPictureParams())

/**
 * Keeps [activity]'s picture-in-picture parameters matching what this view is showing.
 *
 * Parameters are a value the OS reads once, not something it watches, so they go stale as soon as
 * the picture or the play state moves. Auto-enter is where that bites: parameters built once in
 * `onCreate`, while the player is still paused, leave auto-enter off for the whole session and the
 * window never opens by itself.
 *
 * This pushes fresh parameters when the shown aspect or the play state changes, and pushes nothing
 * when nothing a window would notice moved. Close it from the Activity's `onDestroy`.
 *
 * @throws IllegalStateException when the view has no player yet.
 */
public fun KitePlayerView.keepPictureInPictureParamsCurrent(
    activity: Activity,
    autoEnterWhilePlaying: Boolean = true,
): AutoCloseable {
    val player = player
        ?: throw IllegalStateException("assign a player to the view before keeping its parameters current")
    return keepCurrent(player, activity, autoEnterWhilePlaying) { pictureInPictureParams(autoEnterWhilePlaying) }
}

/**
 * Parameters for `Activity.enterPictureInPictureMode`, for an app that shows the picture without a
 * [KitePlayerView], such as a Compose screen (#936).
 *
 * The window takes the picture's shape as it is shown, from [PlayerSnapshot.shownAspect], clamped
 * to what the OS accepts. [sourceRectHint] is the picture's area in the window, so the transition
 * starts from it. On API 31 and later auto-enter is armed while the player plays when
 * [autoEnterWhilePlaying] is set.
 */
public fun KitePlayer.pictureInPictureParams(
    autoEnterWhilePlaying: Boolean = true,
    sourceRectHint: Rect? = null,
): PictureInPictureParams = buildPictureInPictureParams(state.value, autoEnterWhilePlaying, sourceRectHint)

/**
 * Keeps [activity]'s picture-in-picture parameters matching what this player shows, for an app
 * without a [KitePlayerView] (#936). It pushes the same parameters as [pictureInPictureParams],
 * with no source rectangle. Close it from the Activity's `onDestroy`.
 */
public fun KitePlayer.keepPictureInPictureParamsCurrent(
    activity: Activity,
    autoEnterWhilePlaying: Boolean = true,
): AutoCloseable = keepCurrent(this, activity, autoEnterWhilePlaying) { pictureInPictureParams(autoEnterWhilePlaying) }

internal fun buildPictureInPictureParams(
    snapshot: PlayerSnapshot?,
    autoEnterWhilePlaying: Boolean,
    sourceRectHint: Rect?,
): PictureInPictureParams {
    val aspect = pictureInPictureAspect(snapshot?.shownAspect)
    val builder = PictureInPictureParams.Builder()
        .setAspectRatio(Rational(aspect.numerator, aspect.denominator))
    if (sourceRectHint != null && !sourceRectHint.isEmpty) builder.setSourceRectHint(sourceRectHint)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        builder.setAutoEnterEnabled(autoEnterWhilePlaying && snapshot?.status == PlaybackStatus.Playing)
    }
    return builder.build()
}

private fun keepCurrent(
    player: KitePlayer,
    activity: Activity,
    autoEnterWhilePlaying: Boolean,
    params: () -> PictureInPictureParams,
): AutoCloseable {
    // Collected off the main thread and applied on it. Dispatchers.Main would work only for a
    // consumer that also depends on the Android coroutines artifact, which this one does not.
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val main = Handler(Looper.getMainLooper())
    val pump = PipUpdatePump(autoEnterWhilePlaying)
    val closed = AtomicBoolean(false)
    scope.launch {
        player.state.collect { snapshot ->
            if (pump.next(snapshot.shownAspect, snapshot.status) != null) {
                main.post {
                    // An update posted before the close can run after it, and the OS throws for an
                    // Activity it has let go of.
                    if (closed.get() || activity.isFinishing || activity.isDestroyed) return@post
                    activity.setPictureInPictureParams(params())
                }
            }
        }
    }
    return AutoCloseable {
        closed.set(true)
        scope.cancel()
    }
}
