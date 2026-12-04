package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.DatedPlaylist
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The time of day of an HLS stream's positions (#444), from the `EXT-X-PROGRAM-DATE-TIME` tags of
 * its media playlists. FFmpeg's HLS reader ignores the tag, so the HLS path hands this every media
 * playlist its reader serves, with [read], and every address FFmpeg opens, with [opened].
 *
 * The first segment FFmpeg opens starts the position timeline, because FFmpeg's start time is the
 * first timestamp it reads. Each later segment of that playlist starts where the one before it
 * ends; across a gap in the sequence numbers, which a late reload of a live playlist leaves, it
 * starts as far after the last known one as their dates say. A position's time of day is its
 * segment's date plus the offset into the segment.
 *
 * A segment is known by its address, resolved as FFmpeg resolves it. A playlist that names its
 * segments through variables, `EXT-X-DEFINE`, matches no address FFmpeg opens, so it gives no time
 * of day yet.
 *
 * Read by the engine's thread and the callers' while FFmpeg's thread writes, so every member takes
 * the lock. Positions are microseconds of the source's timeline, and times of day are
 * microseconds since 1970 UTC.
 */
internal class HlsTimeOfDay {
    private val lock = SynchronizedObject()

    /** Each media playlist read before the anchor was found, by the address it was read from, oldest first. */
    private val unanchored = LinkedHashMap<String, DatedPlaylist>()

    /** The playlist the first opened segment came from, once one has opened. */
    private var anchorPlaylist: String? = null

    /** The anchored playlist's segments from the anchor on, in order, with their starts. */
    private val placed = ArrayList<PlacedSegment>()

    /** The anchored playlist as it was last read, for the span it lists. */
    private var latest: DatedPlaylist? = null

    /** Takes the media playlist at [address], whose segments' addresses resolve against [base]. */
    fun read(address: String, text: String, base: String = address) {
        val playlist = readDatedPlaylist(text, base) ?: return
        if (playlist.segments.none { it.dateMicros != null }) return
        synchronized(lock) {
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

    /** FFmpeg opened [address]. The first segment of a dated playlist anchors the timeline at zero. */
    fun opened(address: String) {
        synchronized(lock) {
            if (anchorPlaylist != null) return
            for ((key, playlist) in unanchored) {
                val first = playlist.segments.firstOrNull { it.address == address } ?: continue
                anchorAt(key, playlist, first.sequence)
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
            val first = playlist.segments.firstOrNull() ?: return
            anchorAt(address, playlist, first.sequence)
        }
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
    fun positionAt(timeOfDayMicros: Long): Long? = synchronized(lock) {
        for (index in placed.indices.reversed()) {
            val segment = placed[index]
            val date = segment.dateMicros ?: continue
            val offset = timeOfDayMicros - date
            // The end of the last segment is the end of what the stream lists, and still a position.
            val inside = offset >= 0 && (offset < segment.durationMicros || (index == placed.size - 1 && offset == segment.durationMicros))
            if (inside) return@synchronized segment.startMicros + offset
        }
        null
    }

    /** The earliest and the latest moment the anchored playlist lists, as it was last read. */
    fun span(): LongRange? = synchronized(lock) {
        val segments = latest?.segments ?: return@synchronized null
        val first = segments.firstNotNullOfOrNull { it.dateMicros } ?: return@synchronized null
        val last = segments.lastOrNull { it.dateMicros != null } ?: return@synchronized null
        val lastDate = last.dateMicros ?: return@synchronized null
        first..(lastDate + last.durationMicros)
    }

    private fun anchorAt(address: String, playlist: DatedPlaylist, sequence: Long) {
        anchorPlaylist = address
        unanchored.clear()
        var start = 0L
        for (segment in playlist.segments) {
            if (segment.sequence < sequence) continue
            placed += PlacedSegment(segment.sequence, start, segment.durationMicros, segment.dateMicros)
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
                val lastDate = last.dateMicros
                val date = segment.dateMicros
                if (lastDate == null || date == null) return
                last.startMicros + (date - lastDate)
            }
            placed += PlacedSegment(segment.sequence, start, segment.durationMicros, segment.dateMicros)
        }
        // A day of two second segments is about 43,000; the oldest leave first.
        if (placed.size > MAX_PLACED) placed.subList(0, placed.size - MAX_PLACED).clear()
    }

    private class PlacedSegment(val sequence: Long, val startMicros: Long, val durationMicros: Long, val dateMicros: Long?)

    private companion object {
        const val MAX_PLAYLISTS = 16
        const val MAX_PLACED = 100_000
    }
}
