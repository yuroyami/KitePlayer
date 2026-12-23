package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.darwin.NSObjectProtocol

/**
 * The background handle, as `KitePlayer.attachMediaSession` owns it. [window] says whether the small
 * window of picture in picture shows, and is null where there is none.
 */
internal fun backgroundHandling(
    player: KitePlayer,
    policy: BackgroundPolicy,
    window: Flow<Boolean>?,
): AutoCloseable = AppleBackgroundHandle(player, policy, window)

private class AppleBackgroundHandle(
    player: KitePlayer,
    policy: BackgroundPolicy,
    window: Flow<Boolean>?,
) : AutoCloseable {

    private val applier = BackgroundApplier(PlayerSessionTarget(player), policy)
    private val center = NSNotificationCenter.defaultCenter
    private val observers = mutableListOf<NSObjectProtocol>()

    /** On the main queue, like the notifications, so the applier is only ever used from one thread. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        // An app that is not active now is away from the screen, as from the resume of a media
        // control: that is the first trip away, and becoming active the return (#690).
        if (UIApplication.sharedApplication.applicationState != UIApplicationState.UIApplicationStateActive) {
            applier.attachedAway()
        }
        observe(UIApplicationDidEnterBackgroundNotification, foreground = false)
        // Becoming active rather than entering the foreground: the second one also fires on the
        // way through a control centre pull, where the app never actually came back.
        observe(UIApplicationDidBecomeActiveNotification, foreground = true)
        scope.launch {
            player.state.map { it.playsPicture }.distinctUntilChanged().collect(applier::handlePicture)
        }
        if (window != null) {
            scope.launch { window.collect { showing -> applier.handleWindow(showing) } }
        }
    }

    private fun observe(name: String?, foreground: Boolean) {
        observers += center.addObserverForName(
            name = name,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
            usingBlock = { applier.handle(foreground) },
        )
    }

    override fun close() {
        scope.cancel()
        observers.forEach(center::removeObserver)
        observers.clear()
        applier.release()
    }
}
