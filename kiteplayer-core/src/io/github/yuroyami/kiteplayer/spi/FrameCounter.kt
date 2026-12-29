package io.github.yuroyami.kiteplayer.spi

/**
 * Tells the pictures of one video stream by number (#1788). A [PlayerMediaSource] gives one with
 * [PlayerMediaSource.frameCounter]. The times are those of the packets of the stream, and the numbers start at 0.
 */
public interface FrameCounter {
    /** The number of the picture that shows at [micros]: the last one that begins at or before it. */
    public fun numberAt(micros: Long): Long

    /** When picture [number] begins, to a millisecond, or null when the film has no such picture. */
    public fun microsOf(number: Long): Long?

    /** The timecode of picture [number], or null when the stream states no timecode. */
    public fun timecodeOf(number: Long): String?

    /** The number of the picture with [timecode], or null when that is no timecode of this film. */
    public fun numberOf(timecode: String): Long?
}
