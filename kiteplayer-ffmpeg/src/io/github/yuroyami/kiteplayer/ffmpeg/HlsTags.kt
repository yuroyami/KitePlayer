package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.TimedMetadata
import io.github.yuroyami.kiteplayer.network.DatedPlaylist
import kotlin.math.abs
import kotlin.time.Duration.Companion.microseconds

/**
 * The ID3 tags in the fragmented MP4 segments of an HLS stream (#1416), which FFmpeg's MP4 reader
 * skips. The segments' readers hand each tag to [found] with the segment it was in, and the
 * playlists handed to [read] say where that segment is on the stream's timeline.
 *
 * Every playlist has a timeline of its own here, from zero at the first segment it listed, because
 * the tags may be in the sound's segments as well as in the picture's. [HlsTimeOfDay] holds the lock.
 */
internal class HlsTags {
    /** The segments of each playlist by its address, in order, with their starts. */
    private val lists = LinkedHashMap<String, ArrayList<Placed>>()
    private val waiting = ArrayList<Found>()
    private val handedOut = ArrayDeque<TimedMetadata>()

    fun read(address: String, playlist: DatedPlaylist) {
        val placed = lists.remove(address) ?: ArrayList()
        lists[address] = placed
        while (lists.size > MAX_PLAYLISTS) lists.remove(lists.keys.first())
        for (segment in playlist.segments) {
            val last = placed.lastOrNull()
            if (last != null && segment.sequence <= last.sequence) continue
            // Segments that left a live playlist between two reads count as long as the last one known.
            val missed = if (last == null) 0L else segment.sequence - last.sequence - 1
            val start = if (last == null) 0L else last.startMicros + last.durationMicros * (missed + 1)
            placed += Placed(segment.sequence, segment.address, segment.byteOffset, start, segment.durationMicros)
        }
        if (placed.size > MAX_PLACED) placed.subList(0, placed.size - MAX_PLACED).clear()
    }

    /** [tag] was [offsetMicros] into the segment that starts at byte [byteOffset] of [address]. */
    fun found(address: String, byteOffset: Long, offsetMicros: Long, tag: TimedMetadata) {
        waiting += Found(address, byteOffset, offsetMicros, tag)
        if (waiting.size > MAX_WAITING) waiting.removeAt(0)
    }

    /** The tags found since the last call, at their positions. One that several renditions carry comes once. */
    fun take(): List<TimedMetadata> {
        if (waiting.isEmpty()) return emptyList()
        val out = ArrayList<TimedMetadata>()
        for (one in waiting) {
            val segment = lists.values.firstNotNullOfOrNull { list ->
                list.lastOrNull { it.address == one.address && it.byteOffset == one.byteOffset }
                    // The reader of a whole file of segments starts before the first of them, at its `moov`.
                    ?: list.firstOrNull { it.address == one.address && one.byteOffset == 0L }
            } ?: continue
            val tag = one.tag.copy(position = (segment.startMicros + one.offsetMicros).microseconds)
            val known = handedOut.any {
                abs((it.position - tag.position).inWholeMicroseconds) < SAME_MICROS && it.id3.contentEquals(tag.id3)
            }
            if (known) continue
            handedOut.addLast(tag)
            if (handedOut.size > MAX_WAITING) handedOut.removeFirst()
            out += tag
        }
        waiting.clear()
        return out
    }

    private class Placed(val sequence: Long, val address: String, val byteOffset: Long, val startMicros: Long, val durationMicros: Long)

    private class Found(val address: String, val byteOffset: Long, val offsetMicros: Long, val tag: TimedMetadata)

    private companion object {
        /** Two copies of one tag, in the picture's and in the sound's segments, are never this far apart. */
        const val SAME_MICROS = 500_000L
        const val MAX_PLAYLISTS = 16
        const val MAX_PLACED = 100_000
        const val MAX_WAITING = 1_000
    }
}
