package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.DatedPlaylist
import io.github.yuroyami.kiteplayer.network.InbandEventSource
import io.github.yuroyami.kiteplayer.network.hlsDateRange
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.HlsDateRange
import io.github.yuroyami.kiteplayer.PeriodStart
import io.github.yuroyami.kiteplayer.TimedEvent
import io.github.yuroyami.kiteplayer.TimedMetadata
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.Duration.Companion.microseconds

/**
 * The time of day of an HLS stream's positions (#444), from the `EXT-X-PROGRAM-DATE-TIME` tags of
 * its media playlists. FFmpeg's HLS reader ignores the tag, so the HLS path hands this every media
 * playlist its reader serves, with [read], and every address FFmpeg opens, with [opened].
 *
 * The first segment that the playlist lists starts the timeline, also when FFmpeg joins a live
 * stream at a later one, because FFmpeg dates the start of the stream there (#1454). The first
 * segment it opens only says which playlist plays. Each later segment of that playlist starts where the one before it
 * ends; across a gap in the sequence numbers, which a late reload of a live playlist leaves, it
 * starts as far after the last known one as their dates say. A position's time of day is its
 * segment's date plus the offset into the segment.
 *
 * A segment is known by its address, resolved as FFmpeg resolves it. A playlist that names its
 * segments through variables, `EXT-X-DEFINE`, matches no address FFmpeg opens, so it gives no time
 * of day yet.
 *
 * The same timeline places the stream's timed events (#702): each `EXT-X-DATERANGE` tag by its
 * date, and each event the DASH stand-in wrote by its segment, which needs no date. [newEvents]
 * hands out the events it can place, each once, and again when a reload changes one. A playlist with
 * no date and no event gives nothing and anchors nothing, as before.
 *
 * Read by the engine's thread and the callers' while FFmpeg's thread writes, so every member takes
 * the lock. Positions are microseconds of the source's timeline, and times of day are
 * microseconds since 1970 UTC.
 */
internal class HlsTimeOfDay {
    private val lock = SynchronizedObject()

    /** The length of the longest segment that any playlist listed. */
    var longestMicros = 0L
        get() = synchronized(lock) { field }
        private set

    /** Each media playlist read before the anchor was found, by the address it was read from, oldest first. */
    private val unanchored = LinkedHashMap<String, DatedPlaylist>()

    /** The playlist the first opened segment came from, once one has opened. */
    private var anchorPlaylist: String? = null

    /** The anchored playlist's segments, in order, with their starts. The first it listed is at zero. */
    private val placed = ArrayList<PlacedSegment>()

    /** The anchored playlist as it was last read, for the span it lists. */
    private var latest: DatedPlaylist? = null

    /**
     * The attributes of every date range read from any playlist, by its `ID` (#702). A later tag, or
     * a later playlist, adds to what is known: the tag that ends a break often states only the end,
     * and the one that started it may have left the playlist by then (#1201).
     */
    private val dateRanges = LinkedHashMap<String, Map<String, String>>()

    /** The events [newEvents] handed out, by what makes them one event, as they were handed out. */
    private val handedOut = HashMap<Any, TimedEvent>()

    /** True when something was read since [newEvents] last looked. */
    private var changed = false

    /**
     * The reader that finds events in the segments it serves, as the DASH stand-in finds `emsg`
     * boxes (#702), or null. Set once, before the first read.
     */
    var inband: InbandEventSource? = null

    /** The events [inband] found that no placed segment holds yet, with their times on its plan. */
    private val pending = ArrayList<Pair<Long, TimedEvent>>()

    /** The ID3 tags the segments carry, on timelines of their own, which need no date (#1416). */
    private val tags = HlsTags()

    /** [tag] was [offsetMicros] into the segment that starts at byte [byteOffset] of the file at [address]. */
    fun foundTag(address: String, byteOffset: Long, offsetMicros: Long, tag: TimedMetadata) {
        synchronized(lock) { tags.found(address, byteOffset, offsetMicros, tag) }
    }

    /** Takes the media playlist at [address], whose segments' addresses resolve against [base]. */
    fun read(address: String, text: String, base: String = address) {
        val playlist = readDatedPlaylist(text, base) ?: return
        val longest = playlist.segments.maxOfOrNull { it.durationMicros } ?: 0L
        synchronized(lock) {
            tags.read(address, playlist)
            longestMicros = maxOf(longestMicros, longest)
        }
        if (playlist.segments.none { it.dateMicros != null || it.events.isNotEmpty() || it.planMicros != null }) return
        synchronized(lock) {
            for (attributes in playlist.dateRangeAttributes) {
                val id = attributes["ID"] ?: continue
                dateRanges[id] = dateRanges.remove(id).orEmpty() + attributes
                // A live stream's ranges go with the oldest first, as its segments do.
                if (dateRanges.size > MAX_DATE_RANGES) dateRanges.remove(dateRanges.keys.first())
            }
            changed = true
            val anchored = anchorPlaylist
            when {
                anchored == null -> {
                    unanchored.remove(address)
                    unanchored[address] = playlist
                    // A stream has a playlist for each rendition, a few at most.
                    while (unanchored.size > MAX_PLAYLISTS) unanchored.remove(unanchored.keys.first())
                }
                anchored == address -> extend(playlist)
            }
        }
    }

    /** FFmpeg opened [address]. The dated playlist that lists it is the one the timeline follows. */
    fun opened(address: String) {
        synchronized(lock) {
            if (anchorPlaylist != null) return
            for ((key, playlist) in unanchored) {
                if (playlist.segments.none { it.address == address }) continue
                anchorAt(key, playlist)
                changed = true
                return
            }
        }
    }

    /**
     * Anchors on the first segment of the playlist at [address], for a playlist FFmpeg reads with
     * no related opens to report. Only a playlist that has ended starts there: a live one starts a
     * few segments from its end, which only [opened] can say.
     */
    fun anchorAtStart(address: String) {
        synchronized(lock) {
            if (anchorPlaylist != null) return
            val playlist = unanchored[address]?.takeIf { it.ended } ?: return
            if (playlist.segments.isEmpty()) return
            anchorAt(address, playlist)
            changed = true
        }
    }

    /**
     * The timed events that can be placed now and were not handed out as they stand, each at its
     * position on the source's timeline (#702). Cheap when nothing was read since the last call,
     * so the source asks at every packet.
     */
    fun newEvents(): List<TimedEvent> {
        val found = inband?.takeInbandEvents().orEmpty()
        val read = tags.take()
        // The playlist of a DASH stream has its boxes read by the manifest's own reader.
        return synchronized(lock) { newEventsLocked(found) + if (inband == null) read else emptyList() }
    }

    private fun newEventsLocked(found: List<Pair<Long, TimedEvent>>): List<TimedEvent> {
        if (found.isNotEmpty()) {
            pending += found
            if (pending.size > MAX_PENDING) pending.subList(0, pending.size - MAX_PENDING).clear()
            changed = true
        }
        if (!changed) return emptyList()
        changed = false
        if (placed.isEmpty()) return emptyList()
        val out = ArrayList<TimedEvent>()
        fun handOut(identity: Any, event: TimedEvent) {
            if (handedOut[identity] == event) return
            handedOut[identity] = event
            out += event
        }
        for (segment in placed) {
            for (event in segment.events) {
                val at = event.at(segment.startMicros + event.position.inWholeMicroseconds)
                handOut(identityOf(at), at)
            }
        }
        for (attributes in dateRanges.values) {
            val range = hlsDateRange(attributes) ?: continue
            val position = placeDate(range.startDateMillis * 1_000L) ?: continue
            handOut(identityOf(range), range.copy(position = position.microseconds))
        }
        // An event found in a segment goes where its plan time falls in the placed segments; one
        // ahead of them waits for a reload, and one behind them is gone.
        val firstPlan = placed.firstOrNull { it.planMicros != null }?.planMicros
        pending.removeAll { (plan, event) ->
            if (firstPlan == null) return@removeAll false
            if (plan < firstPlan) return@removeAll true
            val segment = placed.lastOrNull { it.planMicros != null && it.planMicros <= plan } ?: return@removeAll true
            val offset = plan - segment.planMicros!!
            if (offset >= segment.durationMicros && segment === placed.last()) return@removeAll false
            val at = event.at(segment.startMicros + offset)
            handOut(identityOf(at), at)
            true
        }
        return out
    }

    /**
     * The position of [timeOfDayMicros]: inside a placed segment as [positionAt] finds it, or past
     * the last dated one by as much as the dates say, for a date range a live playlist lists ahead
     * of its segments. Null before the first placed segment.
     */
    private fun placeDate(timeOfDayMicros: Long): Long? {
        positionAtLocked(timeOfDayMicros)?.let { return it }
        val last = placed.lastOrNull { it.dateMicros != null } ?: return null
        val lastDate = last.dateMicros ?: return null
        val offset = timeOfDayMicros - lastDate
        return if (offset >= 0) last.startMicros + offset else null
    }

    /** The time of day of [positionMicros], or null where the stream states none. */
    fun timeOfDayAt(positionMicros: Long): Long? = synchronized(lock) {
        if (placed.isEmpty()) return@synchronized null
        // The last segment that starts at or before the position, or the first before the start.
        var low = 0
        var high = placed.size - 1
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (placed[middle].startMicros <= positionMicros) low = middle else high = middle - 1
        }
        val segment = placed[low]
        val date = segment.dateMicros ?: return@synchronized null
        val offset = positionMicros - segment.startMicros
        // A position past a segment that is not the last belongs to a gap no date covers.
        if (low < placed.size - 1 && offset > segment.durationMicros) return@synchronized null
        date + offset
    }

    /** The position whose time of day is [timeOfDayMicros], or null where the stream lists none. */
    fun positionAt(timeOfDayMicros: Long): Long? = synchronized(lock) { positionAtLocked(timeOfDayMicros) }

    private fun positionAtLocked(timeOfDayMicros: Long): Long? {
        for (index in placed.indices.reversed()) {
            val segment = placed[index]
            val date = segment.dateMicros ?: continue
            val offset = timeOfDayMicros - date
            // The end of the last segment is the end of what the stream lists, and still a position.
            val inside = offset >= 0 && (offset < segment.durationMicros || (index == placed.size - 1 && offset == segment.durationMicros))
            if (inside) return segment.startMicros + offset
        }
        return null
    }

    /** The earliest and the latest moment the anchored playlist lists, as it was last read. */
    fun span(): LongRange? = synchronized(lock) {
        val segments = latest?.segments ?: return@synchronized null
        val first = segments.firstNotNullOfOrNull { it.dateMicros } ?: return@synchronized null
        val last = segments.lastOrNull { it.dateMicros != null } ?: return@synchronized null
        val lastDate = last.dateMicros ?: return@synchronized null
        first..(lastDate + last.durationMicros)
    }

    private fun anchorAt(address: String, playlist: DatedPlaylist) {
        anchorPlaylist = address
        unanchored.clear()
        var start = 0L
        for (segment in playlist.segments) {
            placed += PlacedSegment(segment.sequence, start, segment.durationMicros, segment.dateMicros, segment.events, segment.planMicros)
            start += segment.durationMicros
        }
        latest = playlist
    }

    /** Places the segments of a reload of the anchored playlist that come after the last one placed. */
    private fun extend(playlist: DatedPlaylist) {
        latest = playlist
        for (segment in playlist.segments) {
            val last = placed.lastOrNull() ?: return
            if (segment.sequence <= last.sequence) continue
            val start = if (segment.sequence == last.sequence + 1) {
                last.startMicros + last.durationMicros
            } else {
                // A gap: the segments between left the playlist before a reload saw them.
                val lastPlan = last.planMicros
                val plan = segment.planMicros
                if (lastPlan != null && plan != null) {
                    placed += PlacedSegment(segment.sequence, last.startMicros + (plan - lastPlan), segment.durationMicros, segment.dateMicros, segment.events, plan)
                    continue
                }
                val lastDate = last.dateMicros
                val date = segment.dateMicros
                if (lastDate == null || date == null) return
                last.startMicros + (date - lastDate)
            }
            placed += PlacedSegment(segment.sequence, start, segment.durationMicros, segment.dateMicros, segment.events, segment.planMicros)
        }
        // A day of two second segments is about 43,000; the oldest leave first.
        if (placed.size > MAX_PLACED) placed.subList(0, placed.size - MAX_PLACED).clear()
    }

    private class PlacedSegment(
        val sequence: Long,
        val startMicros: Long,
        val durationMicros: Long,
        val dateMicros: Long?,
        /** The stand-in's events in the segment, each at its offset into it (#702). */
        val events: List<TimedEvent> = emptyList(),
        /** The segment's start on the DASH stand-in's plan, which places [inband]'s events (#702). */
        val planMicros: Long? = null,
    )

    private companion object {
        /** [this] at [positionMicros] of the source's timeline. */
        fun TimedEvent.at(positionMicros: Long): TimedEvent = when (this) {
            is DashEvent -> copy(position = positionMicros.microseconds)
            is PeriodStart -> copy(position = positionMicros.microseconds)
            is HlsDateRange -> copy(position = positionMicros.microseconds)
            else -> this
        }

        /** What makes two readings one event, as the engine counts them. */
        fun identityOf(event: TimedEvent): Any = when (event) {
            is HlsDateRange -> listOf("hls", event.id)
            is DashEvent -> listOf("dash", event.schemeIdUri, event.value, event.id ?: event.position)
            is PeriodStart -> listOf("period", event.position)
            else -> event
        }

        const val MAX_DATE_RANGES = 1_000
        const val MAX_PENDING = 1_000
        const val MAX_PLAYLISTS = 16
        const val MAX_PLACED = 100_000
    }
}
