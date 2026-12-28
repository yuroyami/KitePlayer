@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.spi.LiveLimits
import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.HlsDateRange
import io.github.yuroyami.kiteplayer.PeriodStart
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.TimedEvent
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/*
 * The timed events of an HLS media playlist (#702): its `EXT-X-DATERANGE` tags, and the events the
 * DASH stand-in writes into the playlists it serves, in a tag of KitePlayer's own that FFmpeg and
 * any other reader skip as an unknown tag.
 */

/** The tag the DASH stand-in writes an event in, before the segment the event falls in. */
internal const val STAND_IN_EVENT_TAG: String = "#EXT-X-KITEPLAYER-EVENT:"

/**
 * The tag the DASH stand-in writes before each segment of a presentation whose segments may carry
 * events (#702): the segment's start on the plan's timeline, in microseconds, which places the
 * events [InbandEventSource] hands out.
 */
internal const val STAND_IN_PLAN_TIME_TAG: String = "#EXT-X-KITEPLAYER-PLAN-TIME:"

/** The tag the DASH stand-in writes what a low-latency manifest asks for in, before the first segment (#1406). */
internal const val STAND_IN_LATENCY_TAG: String = "#EXT-X-KITEPLAYER-LATENCY:"

/** The tag the DASH stand-in ends a playlist with when a protected Period follows that nobody can play (#1522). */
internal const val STAND_IN_PROTECTED_TAG: String = "#EXT-X-KITEPLAYER-PROTECTED:"

/**
 * What the DASH stand-in says of a live stream whose manifest states a delay, or lists its segments
 * before they are complete (#1406). [holdMicros] is the delay behind the time of day to hold, or
 * null when the manifest states none. [aheadMicros] is how far the end of the last listed segment
 * lies past the time of day the playlist was written at, below zero when it lies before it.
 * [arriving] says that a listed segment may still be written, so its bytes come as they are made.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class StandInLatency(
    public val holdMicros: Long?,
    public val aheadMicros: Long,
    public val arriving: Boolean,
    /** How far the delay may go from [holdMicros] (#1582), or null when the manifest does not say. */
    public val limits: LiveLimits? = null,
) {
    internal fun tag(): String =
        STAND_IN_LATENCY_TAG + (holdMicros?.let { "HOLD=$it," } ?: "") + "AHEAD=$aheadMicros,ARRIVING=${if (arriving) "YES" else "NO"}" +
            (limits?.minDelay?.let { ",MIN=${it.inWholeMicroseconds}" } ?: "") + (limits?.maxDelay?.let { ",MAX=${it.inWholeMicroseconds}" } ?: "") +
            (limits?.minSpeed?.let { ",SLOWEST=$it" } ?: "") + (limits?.maxSpeed?.let { ",FASTEST=$it" } ?: "")

    public companion object {
        /** What the media playlist [text] says, or null when the stand-in did not write it or had nothing to say. */
        public fun of(text: String): StandInLatency? {
            val at = text.indexOf(STAND_IN_LATENCY_TAG).takeIf { it >= 0 } ?: return null
            val attributes = parseHlsAttributes(text.substring(at + STAND_IN_LATENCY_TAG.length).substringBefore('\n').trim())
            return StandInLatency(
                attributes["HOLD"]?.toLongOrNull(),
                attributes["AHEAD"]?.toLongOrNull() ?: return null,
                attributes["ARRIVING"] == "YES",
                LiveLimits(
                    attributes["MIN"]?.toLongOrNull()?.microseconds,
                    attributes["MAX"]?.toLongOrNull()?.microseconds,
                    attributes["SLOWEST"]?.toDoubleOrNull(),
                    attributes["FASTEST"]?.toDoubleOrNull(),
                ).takeIf { it != LiveLimits() },
            )
        }
    }
}

/**
 * A reader that finds timed events in the segments it serves (#702), as the DASH stand-in finds
 * the `emsg` boxes of the schemes a manifest declares. Each event comes with its time on the plan's
 * timeline, the time the stand-in's [STAND_IN_PLAN_TIME_TAG] gives each segment.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public interface InbandEventSource {
    /** The events found since the last call, each once, with its time on the plan's timeline in microseconds. */
    public fun takeInbandEvents(): List<Pair<Long, TimedEvent>>
}

/**
 * The attributes of one `EXT-X-DATERANGE` tag's [list]. The addresses of an interstitial's assets are
 * resolved against [base], the playlist's own address, since only here is it known which playlist
 * held the tag (#1141).
 */
internal fun dateRangeAttributes(list: String, base: String): Map<String, String> =
    parseHlsAttributes(list).mapValues { (name, value) ->
        if (base.isNotEmpty() && (name == "X-ASSET-URI" || name == "X-ASSET-LIST")) Playlists.resolve(base, value) else value
    }

/**
 * The date range that [attributes] describe, all those of the `EXT-X-DATERANGE` tags with one `ID`
 * (RFC 8216, section 4.3.2.7), at position zero, which the reader of the stream's timeline
 * replaces. Null with no `ID` or no `START-DATE` it can read. One tag of the range has the start,
 * and a later one may state only what it adds, such as the end of a break (#1201).
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsDateRange(attributes: Map<String, String>): HlsDateRange? {
    val id = attributes["ID"] ?: return null
    val start = attributes["START-DATE"]?.let(::parseProgramDateTimeMicros) ?: return null
    fun seconds(name: String): Duration? = attributes[name]?.trim()?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1_000_000).toLong().microseconds }
    val duration = seconds("DURATION")
        ?: attributes["END-DATE"]?.let(::parseProgramDateTimeMicros)?.takeIf { it >= start }?.let { (it - start).microseconds }
    return HlsDateRange(
        position = Duration.ZERO,
        id = id,
        className = attributes["CLASS"],
        startDateMillis = start.floorDiv(1_000L),
        duration = duration,
        plannedDuration = seconds("PLANNED-DURATION"),
        endOnNext = attributes["END-ON-NEXT"] == "YES",
        attributes = attributes,
    )
}

/**
 * The stand-in's tag for [event], which falls [offsetMicros] into the segment the tag comes before.
 * Every text is written in hexadecimal, so no quote or comma it holds can break the attribute list.
 */
internal fun standInEventTag(offsetMicros: Long, event: TimedEvent): String? = buildString {
    append(STAND_IN_EVENT_TAG).append("OFFSET=").append(offsetMicros)
    event.duration?.let { append(",DURATION=").append(it.inWholeMicroseconds) }
    when (event) {
        is DashEvent -> {
            append(",KIND=DASH,SCHEME=").append(hex(event.schemeIdUri.encodeToByteArray()))
            event.value?.let { append(",VALUE=").append(hex(it.encodeToByteArray())) }
            event.id?.let { append(",ID=").append(hex(it.encodeToByteArray())) }
            append(",DATA=").append(hex(event.messageData))
        }
        is PeriodStart -> {
            append(",KIND=PERIOD,START=").append(event.start.inWholeMicroseconds)
            event.id?.let { append(",ID=").append(hex(it.encodeToByteArray())) }
        }
        else -> return null
    }
}

/** The event of the stand-in's tag [line] and how far into its segment it falls, or null for a tag it cannot read. */
internal fun readStandInEvent(line: String): Pair<Long, TimedEvent>? {
    val attributes = parseHlsAttributes(line.removePrefix(STAND_IN_EVENT_TAG))
    val offset = attributes["OFFSET"]?.toLongOrNull() ?: return null
    val duration = attributes["DURATION"]?.toLongOrNull()?.microseconds
    fun text(name: String): String? = attributes[name]?.let(::unhex)?.decodeToString()
    val event: TimedEvent = when (attributes["KIND"]) {
        "DASH" -> DashEvent(
            position = Duration.ZERO,
            duration = duration,
            schemeIdUri = text("SCHEME") ?: return null,
            value = text("VALUE"),
            id = text("ID"),
            messageData = attributes["DATA"]?.let(::unhex) ?: ByteArray(0),
            inband = false,
        )
        "PERIOD" -> PeriodStart(Duration.ZERO, text("ID"), (attributes["START"]?.toLongOrNull() ?: return null).microseconds, duration)
        else -> return null
    }
    return offset to event
}

private const val HEX_DIGITS = "0123456789abcdef"

private fun hex(bytes: ByteArray): String = buildString(2 + bytes.size * 2) {
    append("0x")
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        append(HEX_DIGITS[value ushr 4]).append(HEX_DIGITS[value and 0x0F])
    }
}

private fun unhex(text: String): ByteArray? {
    val digits = text.removePrefix("0x")
    if (digits.length % 2 != 0) return null
    return ByteArray(digits.length / 2) { index ->
        val high = HEX_DIGITS.indexOf(digits[index * 2].lowercaseChar())
        val low = HEX_DIGITS.indexOf(digits[index * 2 + 1].lowercaseChar())
        if (high < 0 || low < 0) return null
        ((high shl 4) or low).toByte()
    }
}

/** [this] at [offsetMicros], its offset into its segment. */
internal fun TimedEvent.atOffset(offsetMicros: Long): TimedEvent = when (this) {
    is DashEvent -> copy(position = offsetMicros.microseconds)
    is PeriodStart -> copy(position = offsetMicros.microseconds)
    else -> this
}
