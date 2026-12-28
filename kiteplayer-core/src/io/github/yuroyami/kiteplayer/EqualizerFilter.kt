package io.github.yuroyami.kiteplayer

/** What an [EqualizerFilter] does to the sound (#1672). */
public enum class EqualizerFilterKind {
    /** Raises or lowers the sound around a frequency. */
    Peak,

    /** Raises or lowers all that is below a frequency, where half of the gain is reached. */
    LowShelf,

    /** Raises or lowers all that is above a frequency, where half of the gain is reached. */
    HighShelf,

    /** Takes out what is below a frequency, by 12 dB for each octave. It has no gain of its own. */
    LowCut,

    /** Takes out what is above a frequency, by 12 dB for each octave. It has no gain of its own. */
    HighCut,
}

/**
 * One filter of an equaliser with a frequency, a width and a gain of its own (#1672).
 *
 * [EqualizerSettings.filters] takes up to [EqualizerSettings.MAX_FILTERS] of them, which is how a headphone
 * profile is written. Each one is the filter of that kind from the common "Audio EQ Cookbook", so the numbers of
 * a published profile mean the same here as in other equalisers.
 *
 * A peak, a high shelf or a high cut at a frequency that the sound cannot hold, which is half of its sample rate, is
 * left out.
 */
public class EqualizerFilter @Throws(IllegalArgumentException::class) constructor(
    /** What the filter does. */
    public val kind: EqualizerFilterKind,
    /** The centre of a peak, the middle of a shelf or the edge of a cut, in hertz, from 1 to 100,000. */
    public val frequencyHz: Float,
    /** How far the sound is raised or lowered, in decibels, within 40 either way. A cut has none. */
    public val gainDb: Float = 0f,
    /** How narrow the filter is, from 0.05 to 100. A higher value makes a peak narrower and a shelf or a cut steeper. */
    public val q: Float = DEFAULT_Q,
) {
    init {
        require(frequencyHz.isFinite() && frequencyHz in 1f..100_000f) { "the frequency of a filter must be within 1 to 100000 Hz, was $frequencyHz" }
        require(gainDb.isFinite() && gainDb in -MOST_DB..MOST_DB) { "the gain of a filter must be within $MOST_DB dB either way, was $gainDb" }
        require(q.isFinite() && q in 0.05f..100f) { "the q of a filter must be within 0.05 to 100, was $q" }
    }

    /** Whether the filter leaves the sound as it is. */
    internal val isFlat: Boolean get() = gainDb == 0f && kind != EqualizerFilterKind.LowCut && kind != EqualizerFilterKind.HighCut

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EqualizerFilter) return false
        return kind == other.kind &&
            frequencyHz.compareTo(other.frequencyHz) == 0 &&
            gainDb.compareTo(other.gainDb) == 0 &&
            q.compareTo(other.q) == 0
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + frequencyHz.hashCode()
        result = 31 * result + gainDb.hashCode()
        result = 31 * result + q.hashCode()
        return result
    }

    override fun toString(): String = "EqualizerFilter(kind=$kind, frequencyHz=$frequencyHz, gainDb=$gainDb, q=$q)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        kind: EqualizerFilterKind = this.kind,
        frequencyHz: Float = this.frequencyHz,
        gainDb: Float = this.gainDb,
        q: Float = this.q,
    ): EqualizerFilter = EqualizerFilter(kind, frequencyHz, gainDb, q)

    /** The width that a filter has when nothing says it. */
    public companion object {
        /** The [q] of a cut or a shelf with no bump at its edge. */
        public const val DEFAULT_Q: Float = 0.7071f

        internal const val MOST_DB: Float = 40f
    }
}
