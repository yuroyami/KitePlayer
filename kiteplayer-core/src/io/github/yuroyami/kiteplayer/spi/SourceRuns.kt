package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.Pts

/**
 * One stream run of a stream whose codec changes along it (#706). A stream run is a stretch of the
 * stream that plays in one open of the item: it starts with its own initialization and ends where
 * the next stretch in another codec starts.
 */
public class SourceRun(
    /**
     * Names the run from one open of the item to the next, and stays the same while the stream
     * lists the run. [io.github.yuroyami.kiteplayer.DemuxPolicy.streamRun] asks for it.
     */
    public val key: String,
    /** The run's length as its manifest or playlist states it, or null while a live stream has not listed what follows it. */
    public val duration: Pts?,
) {
    init {
        require(key.isNotEmpty()) { "a stream run's key must not be empty" }
    }

    /** Where the run starts in its own open, in microseconds: later than zero for a file of an item of several that a clip cuts (#1686). */
    internal var startsAtUs: Long = 0L

    /** Whether the run ends before its open does. */
    internal var isCut: Boolean = false

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceRun) return false
        return key == other.key && duration == other.duration
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + duration.hashCode()
        return result
    }

    override fun toString(): String = "SourceRun(key=$key, duration=$duration)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        key: String = this.key,
        duration: Pts? = this.duration,
    ): SourceRun = SourceRun(
        key = key,
        duration = duration,
    )
}

/**
 * The stream runs of a stream whose codec changes along it, as one open sees them (#706). See
 * [SourceRun]. Each open counts its own time from zero at its first packet.
 */
public class SourceRuns(
    /** Every run the stream lists, at least two, in play order. A live stream lists its window. */
    public val runs: List<SourceRun>,
    /** The index in [runs] of the run this open plays. */
    public val playing: Int,
    /**
     * Where the playing run ends, in the time this open's packets carry, or null while a live
     * stream lists nothing after it. A live open that starts inside a run does not start at zero.
     */
    public val endsAt: Pts?,
    /** True for a live stream: runs are added at the end, and no run of it can be sought. */
    public val live: Boolean,
) {
    init {
        require(runs.size >= 2) { "a stream in runs lists at least two, was ${runs.size}" }
        require(playing in runs.indices) { "playing must name a listed run, was $playing of ${runs.size}" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceRuns) return false
        return runs == other.runs &&
            playing == other.playing &&
            endsAt == other.endsAt &&
            live == other.live
    }

    override fun hashCode(): Int {
        var result = runs.hashCode()
        result = 31 * result + playing.hashCode()
        result = 31 * result + endsAt.hashCode()
        result = 31 * result + live.hashCode()
        return result
    }

    override fun toString(): String = "SourceRuns(runs=$runs, playing=$playing, endsAt=$endsAt, live=$live)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        runs: List<SourceRun> = this.runs,
        playing: Int = this.playing,
        endsAt: Pts? = this.endsAt,
        live: Boolean = this.live,
    ): SourceRuns = SourceRuns(
        runs = runs,
        playing = playing,
        endsAt = endsAt,
        live = live,
    )
}
