package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.PlaybackError
import kotlin.time.Duration

/**
 * The part of a source that it cannot play, because its protection does not open, after a part that
 * it does play (#1522). The packets of the source end where this part starts.
 */
public class ProtectedPart(
    /** Where the part starts on the source's own timeline, or null while nothing says so, as in a live stream. */
    public val start: Duration?,
    /** Why the part does not play: `DrmUnsupported` or `DrmKeyMissing`. The item fails with it. */
    public val error: PlaybackError,
) {
    override fun equals(other: Any?): Boolean = other is ProtectedPart && start == other.start && error == other.error
    override fun hashCode(): Int = 31 * start.hashCode() + error.hashCode()
    override fun toString(): String = "ProtectedPart(start=$start, error=$error)"
}
