package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerPlatform
import io.github.yuroyami.kiteplayer.view.KitePlayerPictureInPicture
import kotlin.time.Duration

/**
 * Creates the media session for this player, with what an app needs for the lock screen and for
 * background playback, and returns it.
 *
 * - The now playing card and its buttons follow the player.
 * - [background] says what happens when the app leaves the screen, and [pictureInPicture] keeps
 *   the picture decoding while its small window shows. Null leaves that alone.
 * - [interruptions] pauses for a call and when the headphones come out. Null turns that off.
 *
 * The session owns all of it and closes it with the player, so most apps never close it by hand.
 * Call this on the main thread.
 */
@Throws(Exception::class)
public actual fun KitePlayer.attachMediaSession(
    background: BackgroundPolicy?,
    interruptions: InterruptionPolicy?,
    pictureInPicture: KitePlayerPictureInPicture?,
    skipInterval: Duration,
): KitePlayerMediaSession = mediaSessionWith(skipInterval) {
    val player = this@attachMediaSession
    interruptions?.let { add(interruptionHandling(player, it)) }
    background?.let { add(backgroundHandling(player, it, pictureInPicture?.active)) }
}

/**
 * Stops [player] decoding video for a screen nobody is looking at.
 *
 * Watches the two application state notifications. Nothing is registered in the app's own
 * delegate, and nothing is required of it beyond the background audio capability when the policy
 * is [BackgroundPolicy.ContinueAudio].
 *
 * Close the handle with the player.
 */
@Deprecated("Use KitePlayer.attachMediaSession, which owns this part and closes with the player.")
public fun KitePlayerPlatform.attachBackgroundHandling(
    player: KitePlayer,
    policy: BackgroundPolicy = BackgroundPolicy.ContinueAudio,
): AutoCloseable = backgroundHandling(player, policy, window = null)

/**
 * Stops [player] decoding video for a screen nobody is looking at, and keeps it on while the small
 * window of [pictureInPicture] shows.
 *
 * The viewer still watches the picture in that window, so leaving the app parks nothing while it
 * shows. When the window closes while the app is away, the policy acts then, and coming back undoes
 * it as usual. A window the system opens after the app has left brings parked video back.
 *
 * Null behaves exactly as the overload without it. Close the handle with the player.
 */
@Deprecated("Use KitePlayer.attachMediaSession, which owns this part and closes with the player.")
public fun KitePlayerPlatform.attachBackgroundHandling(
    player: KitePlayer,
    policy: BackgroundPolicy = BackgroundPolicy.ContinueAudio,
    pictureInPicture: KitePlayerPictureInPicture?,
): AutoCloseable = backgroundHandling(player, policy, pictureInPicture?.active)

/**
 * Makes [player] behave when something takes the sound away: a call, another app, or the
 * headphones coming out.
 *
 * iOS reports these as audio session notifications rather than as focus. A call arriving is an
 * interruption that began; the system says on the way out whether resuming is allowed, and this
 * only resumes when it says so. Headphones coming out arrive as a route change whose old device
 * has gone.
 *
 * Close the handle with the player.
 */
@Deprecated("Use KitePlayer.attachMediaSession, which owns this part and closes with the player.")
public fun KitePlayerPlatform.attachInterruptionHandling(
    player: KitePlayer,
    policy: InterruptionPolicy = InterruptionPolicy(),
): AutoCloseable = interruptionHandling(player, policy)
