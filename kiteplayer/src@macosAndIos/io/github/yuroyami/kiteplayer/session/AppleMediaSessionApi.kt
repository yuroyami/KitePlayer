package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.view.KitePlayerPictureInPicture
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Creates the media session for this player and returns it. The session closes with the player.
 *
 * - [interruptions] pauses when the headphones come out, and on iOS for a call. Null turns that off.
 * - [background] and [pictureInPicture] say what happens when an iOS app leaves the screen. macOS
 *   ignores both. A session attached while the app is not active counts that as the app having
 *   left: [BackgroundPolicy.ContinueAudio] parks the video at once, and [BackgroundPolicy.PauseAll]
 *   leaves a player that plays already playing and pauses from the next time the app leaves (#690).
 *
 * Call this on the main thread.
 *
 * @throws IllegalArgumentException for a [skipInterval] that is not positive, and whatever the
 *         session's setup threw, after it closed the session, declared for Swift (#652).
 */
@Throws(Exception::class)
public expect fun KitePlayer.attachMediaSession(
    background: BackgroundPolicy? = BackgroundPolicy.ContinueAudio,
    interruptions: InterruptionPolicy? = InterruptionPolicy(),
    pictureInPicture: KitePlayerPictureInPicture? = null,
    skipInterval: Duration = 15.seconds,
): KitePlayerMediaSession
