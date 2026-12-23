package io.github.yuroyami.kiteplayer.view

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.View
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Enters picture in picture with this view's own parameters.
 *
 * The Activity needs `android:supportsPictureInPicture="true"` in its manifest, and the viewer still
 * owns the per-app permission. False means the OS refused, or the device has no picture in picture.
 *
 * The window's play and pause buttons come from an active media session, which
 * `player.attachMediaSession(context)` gives. Without one the window shows the picture and no buttons.
 */
public fun KitePlayerView.enterPictureInPicture(activity: Activity): Boolean =
    hasPictureInPicture(activity) && activity.enterPictureInPictureMode(pictureInPictureParams())

/**
 * Keeps [activity]'s picture-in-picture parameters matching what this view is showing.
 *
 * Parameters are a value the OS reads once, not something it watches, so they go stale as soon as
 * the picture or the play state moves. Auto-enter is where that bites: parameters built once in
 * `onCreate`, while the player is still paused, leave auto-enter off for the whole session and the
 * window never opens by itself.
 *
 * This pushes fresh parameters when the shown aspect, the play state or the picture's place in the
 * window changes, and pushes nothing when nothing a window would notice moved. Auto-enter is on while
 * play is asked for, so Home during a stall or a seek opens the window too. It follows
 * [KitePlayerView.player], so another player on the view, or none, is taken over. Call it on the main
 * thread and close it from the Activity's `onDestroy`.
 *
 * The Activity needs `android:supportsPictureInPicture="true"` in its manifest. The window's buttons
 * come from `player.attachMediaSession(context)`, as [enterPictureInPicture] says. On a device with no
 * picture in picture this does nothing.
 */
public fun KitePlayerView.keepPictureInPictureParamsCurrent(
    activity: Activity,
    autoEnterWhilePlaying: Boolean = true,
): AutoCloseable {
    if (!hasPictureInPicture(activity)) return AutoCloseable {}
    val picture = pictureView
    val keeper = PipParamsKeeper(activity, autoEnterWhilePlaying) {
        Rect().takeIf { picture.getGlobalVisibleRect(it) }
    }
    // A turn or full screen moves the picture with no word from the player (#1421).
    val moved = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> keeper.refreshSoon() }
    val playerChanged = { next: KitePlayer? -> keeper.follow(next) }
    addOnLayoutChangeListener(moved)
    picture.addOnLayoutChangeListener(moved)
    playerWatchers += playerChanged
    keeper.follow(player)
    return AutoCloseable {
        playerWatchers -= playerChanged
        removeOnLayoutChangeListener(moved)
        picture.removeOnLayoutChangeListener(moved)
        keeper.close()
    }
}

/**
 * Parameters for `Activity.enterPictureInPictureMode`, for an app that shows the picture without a
 * [KitePlayerView], such as a Compose screen (#936).
 *
 * The window takes the picture's shape as it is shown, from [PlayerSnapshot.shownAspect], clamped
 * to what the OS accepts. [sourceRectHint] is the picture's area in the window, so the transition
 * starts from it. On API 31 and later auto-enter is armed while play is asked for, a stall and a seek
 * included, when [autoEnterWhilePlaying] is set.
 */
public fun KitePlayer.pictureInPictureParams(
    autoEnterWhilePlaying: Boolean = true,
    sourceRectHint: Rect? = null,
): PictureInPictureParams = buildPictureInPictureParams(state.value, autoEnterWhilePlaying, sourceRectHint)

/**
 * Keeps [activity]'s picture-in-picture parameters matching what this player shows, for an app
 * without a [KitePlayerView] (#936). It pushes the same parameters as [pictureInPictureParams],
 * with no source rectangle. Close it from the Activity's `onDestroy`.
 *
 * The Activity needs `android:supportsPictureInPicture="true"` in its manifest, and the window's
 * buttons come from `player.attachMediaSession(context)`. On a device with no picture in picture this
 * does nothing.
 */
public fun KitePlayer.keepPictureInPictureParamsCurrent(
    activity: Activity,
    autoEnterWhilePlaying: Boolean = true,
): AutoCloseable = if (hasPictureInPicture(activity)) {
    PipParamsKeeper(activity, autoEnterWhilePlaying) { null }.also { it.follow(this) }
} else {
    AutoCloseable {}
}

/** Android 8.0 throws from `setPictureInPictureParams` on a device without the feature (#1421). */
private fun hasPictureInPicture(activity: Activity): Boolean =
    activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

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
        builder.setAutoEnterEnabled(
            autoEnterWhilePlaying && snapshot != null && entersPictureInPicture(snapshot.status, snapshot.playRequested),
        )
    }
    return builder.build()
}

/** Pushes parameters to [activity] at each change that a window would notice. */
private class PipParamsKeeper(
    private val activity: Activity,
    private val autoEnterWhilePlaying: Boolean,
    /** Read on the main thread. */
    private val sourceRect: () -> Rect?,
) : AutoCloseable {
    // Collected off the main thread and applied on it. Dispatchers.Main would work only for a
    // consumer that also depends on the Android coroutines artifact, which this one does not.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())
    private val pump = PipUpdatePump(autoEnterWhilePlaying)
    private val closed = AtomicBoolean(false)
    private val refresh = Runnable { refresh() }
    private var watching: Job? = null

    @Volatile private var player: KitePlayer? = null

    /** Follows [next] in place of the player before, or none. */
    fun follow(next: KitePlayer?) {
        watching?.cancel()
        player = next
        refreshSoon()
        watching = next?.let { followed ->
            scope.launch {
                followed.state
                    .map { Triple(it.shownAspect, it.status, it.playRequested) }
                    .distinctUntilChanged()
                    .collect { refreshSoon() }
            }
        }
    }

    /** One refresh on the main thread, however many changes ask for it before it runs. */
    fun refreshSoon() {
        main.removeCallbacks(refresh)
        main.post(refresh)
    }

    private fun refresh() {
        // An update posted before the close can run after it, and the OS throws for an Activity it
        // has let go of.
        if (closed.get() || activity.isFinishing || activity.isDestroyed) return
        val snapshot = player?.state?.value
        val rect = sourceRect()
        val changed = pump.next(
            shownAspect = snapshot?.shownAspect,
            status = snapshot?.status ?: PlaybackStatus.Idle,
            playRequested = snapshot?.playRequested == true,
            sourceRect = rect?.let { PipRect(it.left, it.top, it.right, it.bottom) },
        )
        if (changed != null) {
            activity.setPictureInPictureParams(buildPictureInPictureParams(snapshot, autoEnterWhilePlaying, rect))
        }
    }

    override fun close() {
        closed.set(true)
        scope.cancel()
        main.removeCallbacks(refresh)
    }
}
