package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Creates the media session for this player, with what an Apple TV app needs for the Now Playing card
 * and for playback behind another screen, and returns it.
 *
 * - The card and the buttons of the remote follow the player.
 * - [background] says what happens when the app leaves the screen. Null leaves that alone.
 * - [interruptions] pauses when another app takes the sound. Null turns that off.
 *
 * This is the call of iOS without picture in picture, which the player does not have on tvOS. The
 * session owns all of it and closes it with the player, so most apps never close it by hand. Call
 * this on the main thread.
 *
 * @throws IllegalArgumentException for a [skipInterval] that is not positive, and whatever the
 *         session's setup threw, after it closed the session.
 */
@Throws(Exception::class)
public fun KitePlayer.attachMediaSession(
    background: BackgroundPolicy? = BackgroundPolicy.ContinueAudio,
    interruptions: InterruptionPolicy? = InterruptionPolicy(),
    skipInterval: Duration = 15.seconds,
): KitePlayerMediaSession = mediaSessionWith(skipInterval) {
    val player = this@attachMediaSession
    interruptions?.let { add(interruptionHandling(player, it)) }
    background?.let { add(backgroundHandling(player, it, window = null)) }
}
