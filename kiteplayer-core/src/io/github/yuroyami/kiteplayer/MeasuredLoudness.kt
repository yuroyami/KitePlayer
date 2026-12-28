package io.github.yuroyami.kiteplayer

/**
 * How loud a whole item is, from [KitePlayer.measureLoudness] or [PlayerEvent.LoudnessMeasured], for
 * [MediaItem.loudness] (#1679).
 *
 * @throws IllegalArgumentException when a value is not finite, or the peak is negative
 */
public class MeasuredLoudness @Throws(IllegalArgumentException::class) constructor(
    /** The loudness of the whole item in LUFS, as ITU-R BS.1770 measures it, with its silences left out. */
    public val lufs: Float,
    /** The highest sample, where 1 is full scale. A gain stops where it would bring this past full scale. */
    public val peak: Float,
) {
    init {
        require(lufs.isFinite()) { "the loudness must be finite, was $lufs" }
        require(peak.isFinite() && peak >= 0f) { "the peak must be finite and not negative, was $peak" }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is MeasuredLoudness && lufs.compareTo(other.lufs) == 0 && peak.compareTo(other.peak) == 0

    override fun hashCode(): Int = 31 * lufs.hashCode() + peak.hashCode()

    override fun toString(): String = "MeasuredLoudness(lufs=$lufs, peak=$peak)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(lufs: Float = this.lufs, peak: Float = this.peak): MeasuredLoudness = MeasuredLoudness(lufs, peak)
}
