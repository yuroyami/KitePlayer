package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.DatedPlaylist
import io.github.yuroyami.kiteplayer.network.StandInLatency
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.TimeSource

/**
 * The window of a sliding live HLS playlist, or of a live DASH stream through its stand-in (#677):
 * from the oldest moment the playlist lists to its live edge, in microseconds from the start of the
 * first segment FFmpeg opened. The HLS path hands this every media playlist its reader serves, with
 * [read], and every address FFmpeg opens, with [opened], as it does [HlsTimeOfDay].
 *
 * Only a playlist that slides has a window: one with no `EXT-X-PLAYLIST-TYPE` and no `EXT-X-ENDLIST`.
 * An `EVENT` playlist keeps every segment, so it has a length that grows, [eventLength] (#1453).
 * The first segment FFmpeg opens anchors the timeline at zero, and each segment after it starts
 * where the one before it ends, by its sequence number. The window keeps the length it had at the
 * first reading, because the DASH stand-in lists a reload from the segment FFmpeg reads (#969),
 * not from the window's start; a playlist whose window grows widens it.
 *
 * A live DASH stream whose manifest states a delay has its edge at the packager's time of day
 * instead (#1406). Its playlist lists segments that end after that, some of them not begun yet, and
 * says how far, as [StandInLatency] has it. The edge then moves on with [elapsedMicros].
 *
 * FFmpeg's thread writes while the engine reads, so every member takes the lock.
 */
internal class HlsLiveWindow(
    private val elapsedMicros: () -> Long = TimeSource.Monotonic.markNow().let { opened -> { opened.elapsedNow().inWholeMicroseconds } },
) {
    private val lock = SynchronizedObject()

    /** Each live media playlist read before the anchor was found, by its address, oldest first. */
    private val unanchored = LinkedHashMap<String, DatedPlaylist>()

    /** The addresses in [unanchored] of a playlist of the type `EVENT`. */
    private val events = HashSet<String>()

    /** The playlist the first opened segment came from, once one has opened. */
    private var anchorPlaylist: String? = null

    /** The last sequence number placed, and where its segment ends. */
    private var lastSequence = 0L
    private var lastEndMicros = 0L

    /** The start of the newest reading's first segment, and the longest window read. */
    private var firstStartMicros = 0L
    private var lengthMicros = 0L

    /** False once the anchored playlist ended or stopped sliding. */
    private var sliding = false

    /** True for an anchored playlist that lists the whole stream from its start. */
    private var event = false

    /** True once the anchored playlist ended. */
    private var ended = false

    /** The length of the segments listed before the first one FFmpeg opened. */
    private var joinMicros = 0L

    /** What each live playlist says of its delay, by its address, and when that was read (#1406). */
    private class Said(val latency: StandInLatency, val atMicros: Long)

    private val latencies = HashMap<String, Said>()

    /** True once a playlist said that its segments may still be written as FFmpeg reads them (#1406). */
    val arriving: Boolean get() = synchronized(lock) { latencies.values.any { it.latency.arriving } }

    /** Where the newest reading of the anchored playlist stands, for [HlsLiveClock]. */
    class Placed(
        val address: String,
        /** The number of the first segment FFmpeg opened. */
        val firstSequence: Long,
        /** Where each listed segment ends, by its number, with the place before the first one. */
        val ends: Map<Long, Long>,
        val edgeMicros: Long,
        /** The numbers of the segments that start a part with a clock of its own. */
        val parts: Set<Long>,
        /** How long ago that reading was. */
        val sinceMicros: Long,
        /** False when the numbers are the player's own, as those of a low-latency stream. */
        val numbered: Boolean,
    )

    /** Each discontinuity read, by the number of the segment after it, for each playlist. */
    private val parts = HashMap<String, MutableSet<Long>>()
    private var firstSequence = 0L
    private var ends: Map<Long, Long> = emptyMap()
    private var readAtMicros = 0L

    fun placed(): Placed? = synchronized(lock) {
        val address = anchorPlaylist ?: return@synchronized null
        if (ends.isEmpty()) return@synchronized null
        Placed(
            address.substringBefore('?'), firstSequence, ends, lastEndMicros, parts[address].orEmpty().toSet(),
            elapsedMicros() - readAtMicros, holdBackMicros == null,
        )
    }

    private fun place(segments: List<io.github.yuroyami.kiteplayer.network.DatedSegment>) {
        readAtMicros = elapsedMicros()
        val placed = HashMap<Long, Long>()
        var end = lastEndMicros
        for (segment in segments.asReversed()) {
            placed[segment.sequence] = end
            end -= segment.durationMicros
        }
        placed[segments.first().sequence - 1] = end
        ends = placed
    }

    /** Takes the media playlist at [address], whose segments resolve against [base]. */
    fun read(address: String, text: String, base: String = address) {
        val playlist = readDatedPlaylist(text, base) ?: return
        val slides = !playlist.ended && !text.contains("#EXT-X-PLAYLIST-TYPE:")
        val grows = !playlist.ended && text.contains("#EXT-X-PLAYLIST-TYPE:EVENT")
        val latency = StandInLatency.of(text)
        val asks = if (slides) reserveOf(text) else null
        synchronized(lock) {
            if (asks != null) reserveMicros = asks
            if (latency != null) latencies[address] = Said(latency, elapsedMicros()) else latencies.remove(address)
            val anchored = anchorPlaylist
            if (slides && (anchored == null || anchored == address)) {
                val known = parts.getOrPut(address) { HashSet() }
                known += partsOf(text)
                // A list of days keeps only what an open can still start in.
                val oldest = minOf(playlist.segments.firstOrNull()?.sequence ?: 0L, if (anchored == null) Long.MAX_VALUE else firstSequence)
                if (known.size > MOST_PARTS) known.removeAll { it < oldest }
            }
            when {
                anchored == null -> {
                    // An event that ended before FFmpeg opened a segment of it is a whole film.
                    unanchored.remove(address)
                    if (!slides && !grows || playlist.segments.isEmpty()) return
                    unanchored[address] = playlist
                    if (grows) events += address else events -= address
                    while (unanchored.size > MAX_PLAYLISTS) unanchored.remove(unanchored.keys.first())
                }
                anchored == address -> {
                    if (event && playlist.ended) ended = true
                    if (event) extend(playlist) else if (slides) extend(playlist) else sliding = false
                }
            }
        }
    }

    /** FFmpeg opened [address]. The first segment of a live playlist anchors the timeline at zero. */
    fun opened(address: String) {
        synchronized(lock) {
            if (anchorPlaylist != null) return
            for ((key, playlist) in unanchored) {
                val index = playlist.segments.indexOfFirst { it.address == address }
                if (index < 0) continue
                anchorPlaylist = key
                unanchored.clear()
                parts.keys.retainAll { it == key }
                val segments = playlist.segments
                var before = 0L
                for (i in 0 until index) before += segments[i].durationMicros
                var after = 0L
                for (i in index until segments.size) after += segments[i].durationMicros
                lastSequence = segments.last().sequence
                lastEndMicros = after
                firstStartMicros = -before
                lengthMicros = before + after
                joinMicros = before
                firstSequence = segments[index].sequence
                place(segments)
                event = key in events
                sliding = !event
                events.clear()
                return
            }
        }
    }

    /** How far behind the edge a low-latency playlist asks to be played, in microseconds (#458). */
    private var holdBackMicros: Long? = null

    /** Takes the distance from the edge that a low-latency playlist asks for (#458). */
    fun holdBack(micros: Long) = synchronized(lock) { holdBackMicros = micros }

    /** The distance from the edge the stream asks for, while it has a window, or null (#458). */
    fun holdBack(): Long? = synchronized(lock) {
        (latencies[anchorPlaylist]?.latency?.holdMicros ?: holdBackMicros)?.takeIf { sliding && anchorPlaylist != null }
    }

    /** How far from [holdBack] the stream lets a player go (#1582), or null. */
    fun limits(): io.github.yuroyami.kiteplayer.spi.LiveLimits? = synchronized(lock) { latencies[anchorPlaylist]?.latency?.limits }

    /** How far behind its edge an ordinary live playlist asks to be played, in microseconds (#1891). */
    private var reserveMicros: Long? = null

    /** What to gather after the stream ran dry: the distance from the edge that it asks for (#1891). */
    fun reserve(): Long? = synchronized(lock) { holdBack() ?: reserveMicros?.takeIf { sliding && anchorPlaylist != null } }

    /** The window from its oldest listed moment to its edge, or null for a stream that does not slide. */
    fun window(): LongRange? = synchronized(lock) {
        if (!sliding || anchorPlaylist == null) return@synchronized null
        val edge = latencies[anchorPlaylist]?.let { lastEndMicros - it.latency.aheadMicros + (elapsedMicros() - it.atMicros) } ?: lastEndMicros
        val start = minOf(firstStartMicros, lastEndMicros - lengthMicros)
        start..maxOf(edge, start)
    }

    /**
     * How much of a live stream its playlist listed before the first segment FFmpeg opened, or zero.
     * FFmpeg dates the start of the stream that much earlier.
     */
    fun joined(): Long = synchronized(lock) { joinMicros }

    /** The length of an event as its newest playlist lists it, or null for any other stream (#1453). */
    fun eventLength(): Long? = synchronized(lock) { if (event) lastEndMicros + joinMicros else null }

    /** True while the event that plays goes on, so its length still grows (#1453). */
    fun eventGrows(): Boolean = synchronized(lock) { event && !ended }

    private fun extend(playlist: DatedPlaylist) {
        val segments = playlist.segments
        if (segments.isEmpty()) return
        var end = lastEndMicros
        var sequence = lastSequence
        for (segment in segments) {
            if (segment.sequence <= sequence) continue
            // A gap of sequence numbers a late reload left is counted at the length of the segment after it.
            end += (segment.sequence - sequence) * segment.durationMicros
            sequence = segment.sequence
        }
        lastSequence = sequence
        lastEndMicros = end
        if (segments.last().sequence == sequence) place(segments)
        var listed = 0L
        for (segment in segments) listed += segment.durationMicros
        firstStartMicros = end - listed
        lengthMicros = maxOf(lengthMicros, listed)
    }

    companion object {
        private const val MAX_PLAYLISTS = 16
        private const val MOST_PARTS = 256

        /** The numbers of the segments in the media playlist [text] that follow an `EXT-X-DISCONTINUITY`. */
        private fun partsOf(text: String): List<Long> {
            if ("#EXT-X-DISCONTINUITY" !in text) return emptyList()
            val found = ArrayList<Long>()
            var sequence = 0L
            var marked = false
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    line == "#EXT-X-DISCONTINUITY" -> marked = true
                    line.isEmpty() || line.startsWith("#") -> Unit
                    else -> {
                        if (marked) found += sequence
                        marked = false
                        sequence++
                    }
                }
            }
            return found
        }

        /** The `HOLD-BACK` of the media playlist [text], or the three target durations that stand for it. */
        private fun reserveOf(text: String): Long? {
            fun after(tag: String) = text.lineSequence().firstOrNull { it.startsWith(tag) }?.substringAfter(':')
            val seconds = after("#EXT-X-SERVER-CONTROL:")?.let { parseHlsAttributes(it)["HOLD-BACK"]?.toDoubleOrNull() }
                ?: after("#EXT-X-TARGETDURATION:")?.trim()?.toDoubleOrNull()?.times(3)
            return seconds?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1_000_000).toLong() }
        }

        /**
         * FFmpeg's `live_start_index` for an open [behindMicros] behind the edge of the sliding media
         * playlist [text]: minus the number of segments from the one that holds that moment, or the
         * one before it, to the end. Null when [text] is no sliding media playlist.
         */
        fun startIndex(text: String, behindMicros: Long): Int? {
            if (text.contains("#EXT-X-PLAYLIST-TYPE:")) return null
            val playlist = readDatedPlaylist(text, "") ?: return null
            if (playlist.ended || playlist.segments.isEmpty()) return null
            val segments = playlist.segments
            // The edge of a low-latency DASH list is the time of day, not its end (#1406).
            val behindEnd = behindMicros + (StandInLatency.of(text)?.aheadMicros ?: 0L)
            var fromEnd = 0L
            var count = 0
            for (index in segments.indices.reversed()) {
                fromEnd += segments[index].durationMicros
                count++
                // The segment that holds the moment, and one more: the playlist may have grown by a
                // segment since the window the target was read from.
                if (fromEnd > behindEnd) {
                    if (index > 0) count++
                    break
                }
            }
            return -count
        }
    }
}
