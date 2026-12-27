package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackSummary
import io.github.yuroyami.kiteplayer.QualityTime
import io.github.yuroyami.kiteplayer.SummaryEnd
import kotlinx.atomicfu.atomic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** What a moment of an item's showing counts as (#1539). */
internal enum class ShowingPart { Starting, Playing, Paused, Loading, Seeking, AdBreak }

/** The quality that plays, without its time. */
internal data class ShownQuality(val width: Int?, val height: Int?, val bitrate: Long?)

/** The player's counters that a summary takes the difference of. */
internal class ShowingTotals(val droppedPictures: Long, val bytes: Long)

/**
 * Adds up how the item that plays now goes (#1539). The actor tells it each change, and [now] reads it from
 * any thread, so what it holds is one immutable value that each change replaces.
 */
internal class ShowingMeter(private val nanos: () -> Long, private val totals: () -> ShowingTotals) {
    /** The pictures dropped since the player was made. */
    fun droppedPictures(): Long = totals().droppedPictures


    private class Showing(
        val itemId: String?,
        val queueIndex: Int,
        val openedAhead: Boolean,
        val from: ShowingTotals,
        /** The part that runs since [sinceNanos], which [times] does not hold yet. */
        val part: ShowingPart,
        val sinceNanos: Long,
        val quality: ShownQuality?,
        val times: Map<ShowingPart, Long> = emptyMap(),
        val qualities: Map<ShownQuality, Long> = emptyMap(),
        val firstPicture: Duration? = null,
        val stops: Int = 0,
        val seeks: Int = 0,
        /** Whether a seek came since it last played, so a wait is that seek's. */
        val sought: Boolean = false,
    ) {
        /** Whether it has played, after which a wait is a stop and no longer part of the start. */
        val hasPlayed: Boolean get() = part == ShowingPart.Playing || ShowingPart.Playing in times

        fun with(
            atNanos: Long,
            part: ShowingPart = this.part,
            quality: ShownQuality? = this.quality,
            firstPicture: Duration? = this.firstPicture,
            stops: Int = this.stops,
            seeks: Int = this.seeks,
            sought: Boolean = this.sought,
        ): Showing {
            val spent = (atNanos - sinceNanos).coerceAtLeast(0)
            val known = this.quality
            return Showing(
                itemId, queueIndex, openedAhead, from, part, atNanos, quality,
                times = times + (this.part to (times[this.part] ?: 0) + spent),
                qualities = if (this.part == ShowingPart.Playing && known != null) qualities + (known to (qualities[known] ?: 0) + spent) else qualities,
                firstPicture = firstPicture,
                stops = stops,
                seeks = seeks,
                sought = sought,
            )
        }

        fun summary(atNanos: Long, now: ShowingTotals, end: SummaryEnd? = null, error: PlaybackError? = null): PlaybackSummary {
            val all = with(atNanos)
            fun time(of: ShowingPart) = (all.times[of] ?: 0).nanoseconds
            return PlaybackSummary(
                itemId = itemId,
                queueIndex = queueIndex,
                end = end,
                error = error?.let { typeName(it) },
                errorReason = (error as? PlaybackError.SourceUnavailable)?.reason,
                openedAhead = openedAhead,
                timeToFirstPicture = firstPicture,
                starting = time(ShowingPart.Starting),
                playing = time(ShowingPart.Playing),
                paused = time(ShowingPart.Paused),
                loading = time(ShowingPart.Loading),
                stops = stops,
                seeking = time(ShowingPart.Seeking),
                seeks = seeks,
                adBreaks = time(ShowingPart.AdBreak),
                qualities = all.qualities.filterValues { it > 0 }.map { (quality, spent) -> QualityTime(quality.width, quality.height, quality.bitrate, spent.nanoseconds) },
                droppedPictures = (now.droppedPictures - from.droppedPictures).coerceAtLeast(0),
                bytes = (now.bytes - from.bytes).coerceAtLeast(0),
            )
        }
    }

    private val showing = atomic<Showing?>(null)

    /** The totals of the last change, for a reader that may not ask the session. */
    private val lastTotals = atomic(ShowingTotals(0, 0))

    val runs: Boolean get() = showing.value != null

    /** An item begins. The showing before it must have ended. */
    fun begin(itemId: String?, queueIndex: Int, openedAhead: Boolean, part: ShowingPart = ShowingPart.Starting) {
        val from = totals().also { lastTotals.value = it }
        showing.value = Showing(itemId, queueIndex, openedAhead, from, part, nanos(), quality = null)
    }

    /**
     * What plays now is a [part] of the showing in [quality]. A wait is told as [ShowingPart.Loading] and
     * counts as the start until the item has played, and as the seek when it follows one. With
     * [networkIsAway] a break is over: its asset ended with the network.
     */
    fun follow(part: ShowingPart, quality: ShownQuality?, networkIsAway: Boolean = false) {
        val now = showing.value ?: return
        lastTotals.value = totals()
        val counted = when {
            part != ShowingPart.Loading && part != ShowingPart.Seeking -> part
            // The item comes back from its break, and the break lasts until it does.
            now.part == ShowingPart.AdBreak && !networkIsAway -> ShowingPart.AdBreak
            !now.hasPlayed -> ShowingPart.Starting
            part == ShowingPart.Loading && now.sought -> ShowingPart.Seeking
            else -> part
        }
        if (counted == now.part && quality == now.quality) return
        val stops = if (counted == ShowingPart.Loading && now.part != ShowingPart.Loading) now.stops + 1 else now.stops
        val sought = when (counted) {
            ShowingPart.Playing -> false
            ShowingPart.Seeking -> true
            else -> now.sought
        }
        showing.value = now.with(nanos(), part = counted, quality = quality, stops = stops, sought = sought)
    }

    fun firstPicture(after: Duration) {
        val now = showing.value ?: return
        if (now.firstPicture == null) showing.value = now.with(nanos(), firstPicture = after)
    }

    fun landed() {
        val now = showing.value ?: return
        showing.value = now.with(nanos(), seeks = now.seeks + 1, sought = now.part != ShowingPart.Playing)
    }

    /** Reads the counters again, for [now]. */
    fun count() {
        if (runs) lastTotals.value = totals()
    }

    /** Ends the showing, or null when none runs. */
    fun finish(end: SummaryEnd, error: PlaybackError? = null): PlaybackSummary? {
        val last = showing.value ?: return null
        showing.value = null
        return last.summary(nanos(), totals(), end, error)
    }

    /** How the item that plays now goes so far, or null with none. From any thread. */
    fun now(): PlaybackSummary? = showing.value?.summary(nanos(), lastTotals.value)
}

/** [text] as a JSON string with its quotes. */
internal fun jsonText(text: String): String = buildString {
    append('"')
    for (char in text) {
        when {
            char == '"' || char == '\\' -> append('\\').append(char)
            char < ' ' || char == '\u2028' || char == '\u2029' || char.isSurrogate() -> append("\\u").append(char.code.toString(16).padStart(4, '0'))
            else -> append(char)
        }
    }
    append('"')
}
