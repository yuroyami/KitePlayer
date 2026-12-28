package io.github.yuroyami.kiteplayer.spi

/**
 * The loudness that a file states about one sound outside its tags (#1285), as LAME does in the header
 * of an MP3. Each value is null when the file does not state it. The gains are in decibels, and a peak
 * of 1 is full scale.
 */
public class StreamReplayGain(
    /** The gain that brings this track to the reference loudness. */
    public val trackGainDb: Float? = null,
    /** The highest sample of this track. */
    public val trackPeak: Float? = null,
    /** The gain for the whole album, which keeps its quiet tracks quiet. */
    public val albumGainDb: Float? = null,
    /** The highest sample of the album. */
    public val albumPeak: Float? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is StreamReplayGain &&
            trackGainDb == other.trackGainDb &&
            trackPeak == other.trackPeak &&
            albumGainDb == other.albumGainDb &&
            albumPeak == other.albumPeak

    override fun hashCode(): Int {
        var result = trackGainDb.hashCode()
        result = 31 * result + trackPeak.hashCode()
        result = 31 * result + albumGainDb.hashCode()
        result = 31 * result + albumPeak.hashCode()
        return result
    }

    override fun toString(): String =
        "StreamReplayGain(trackGainDb=$trackGainDb, trackPeak=$trackPeak, albumGainDb=$albumGainDb, albumPeak=$albumPeak)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        trackGainDb: Float? = this.trackGainDb,
        trackPeak: Float? = this.trackPeak,
        albumGainDb: Float? = this.albumGainDb,
        albumPeak: Float? = this.albumPeak,
    ): StreamReplayGain = StreamReplayGain(trackGainDb, trackPeak, albumGainDb, albumPeak)
}
