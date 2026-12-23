package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.HlsDateRange
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PeriodStart
import io.github.yuroyami.kiteplayer.Scte35Splice
import io.github.yuroyami.kiteplayer.TimedEvent
import io.github.yuroyami.kiteplayer.TimedMetadata
import kotlin.time.Duration

/** [this] at [position], the same event otherwise. */
internal fun TimedEvent.at(position: Duration): TimedEvent = when (this) {
    is HlsDateRange -> copy(position = position)
    is DashEvent -> copy(position = position)
    is Scte35Splice -> copy(position = position)
    is PeriodStart -> copy(position = position)
    is TimedMetadata -> copy(position = position)
}

/**
 * What makes two readings one event (#702): the `ID` of a date range, which RFC 8216 keeps for the
 * same range across reloads; the scheme, value and id of a DASH event, as ISO/IEC 23009-1, 5.10.4,
 * asks a client to drop the repeats of; the position of a Period start; the position and bytes of an
 * ID3 tag; and the position and bytes
 * of a splice, or the position, event id and direction of a `splice_insert`, whose other bytes may
 * change when it is sent again (#1171).
 */
private fun TimedEvent.identity(): Any = when (this) {
    is HlsDateRange -> listOf("hls", id)
    is DashEvent -> if (id == null) listOf("dash", schemeIdUri, value, position, messageData.toList()) else listOf("dash", schemeIdUri, value, id)
    is Scte35Splice -> listOf("scte35", position, spliceInsertKey() ?: section.toList())
    is PeriodStart -> listOf("period", position)
    is TimedMetadata -> listOf("id3", position, id3.toList())
}

/**
 * The `splice_event_id` of a `splice_insert` with whether it leaves the programme or comes back to
 * it, which share one id (ANSI/SCTE 35, 9.7.3), or null for any other section or an encrypted one.
 */
private fun Scte35Splice.spliceInsertKey(): List<Any>? {
    if (commandType != Scte35Splice.SPLICE_INSERT || section.size < 20) return null
    val encrypted = section[4].toInt() and 0x80 != 0
    val cancelled = section[18].toInt() and 0x80 != 0
    if (encrypted || cancelled) return null
    return section.slice(14..17) + (section[19].toInt() and 0x80)
}

/**
 * [known] with [read] taken in: an event read again replaces the one with its identity, the list
 * stays sorted by position, in reading order among equals, and keeps the newest
 * [KitePlayer.MAX_TIMED_EVENTS] by position.
 */
internal fun mergeTimedEvents(known: List<TimedEvent>, read: List<TimedEvent>): List<TimedEvent> {
    if (read.isEmpty()) return known
    val byIdentity = LinkedHashMap<Any, TimedEvent>()
    for (event in known) byIdentity[event.identity()] = event
    for (event in read) {
        val identity = event.identity()
        byIdentity.remove(identity)
        byIdentity[identity] = event
    }
    val sorted = byIdentity.values.sortedBy { it.position }
    return if (sorted.size > KitePlayer.MAX_TIMED_EVENTS) sorted.takeLast(KitePlayer.MAX_TIMED_EVENTS) else sorted
}
