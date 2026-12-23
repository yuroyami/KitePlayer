package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.KitePlayer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Mirrors [player] into the system's now playing card and routes its buttons back, on iOS, tvOS and
 * macOS. Code shared between them builds and closes one through this declaration; setting a
 * picture is `setArtwork` on each platform, with that platform's image type.
 *
 * The card and the buttons are process-wide, so one session owns them at a time. Building another
 * takes them over, and the first player keeps playing.
 *
 * @param skipInterval how far the skip back and skip forward buttons move. Positive.
 * @throws IllegalArgumentException for a [skipInterval] that is not positive, declared so a Swift
 *         app catches it rather than ending (#652).
 */
public expect class KitePlayerMediaSession @Throws(IllegalArgumentException::class) constructor(
    player: KitePlayer,
    skipInterval: Duration = 15.seconds,
) : AutoCloseable {

    /** Apple has no token to hand out; the card is process-wide. Always null. */
    public val platformToken: Any?

    /** Always true on Apple platforms. */
    public val isAvailable: Boolean

    /** Closes what this session owns, then the card. Only the first call does anything. */
    override fun close()
}
