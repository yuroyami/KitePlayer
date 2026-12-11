package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.DatedPlaylist
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The window of a sliding live HLS playlist, or of a live DASH stream through its stand-in (#677):
 * from the oldest moment the playlist lists to its live edge, in microseconds from the start of the
 * first segment FFmpeg opened. The HLS path hands this every media playlist its reader serves, with
 * [read], and every address FFmpeg opens, with [opened], as it does [HlsTimeOfDay].
 *
 * Only a playlist that slides counts: one with no `EXT-X-PLAYLIST-TYPE` and no `EXT-X-ENDLIST`.
 * The first segment FFmpeg opens anchors the timeline at zero, and each segment after it starts
 * where the one before it ends, by its sequence number. The window keeps the length it had at the
 * first reading, because the DASH stand-in lists a reload from the segment FFmpeg reads (#969),
 * not from the window's start; a playlist whose window grows widens it.
 *
 * FFmpeg's thread writes while the engine reads, so every member takes the lock.
 */
internal class HlsLiveWindow {
    private val lock = SynchronizedObject()

    /** Each sliding media playlist read before the anchor was found, by its address, oldest first. */
    private val unanchored = LinkedHashMap<String, DatedPlaylist>()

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

    /** Takes the media playlist at [address], whose segments resolve against [base]. */
    fun read(address: String, text: String, base: String = address) {
        val playlist = readDatedPlaylist(text, base) ?: return
        val slides = !playlist.ended && !text.contains("#EXT-X-PLAYLIST-TYPE:")
        synchronized(lock) {
            val anchored = anchorPlaylist
            when {
                anchored == null -> {
                    if (!slides || playlist.segments.isEmpty()) return
                    unanchored.remove(address)
                    unanchored[address] = playlist
                    while (unanchored.size > MAX_PLAYLISTS) unanchored.remove(unanchored.keys.first())
                }
                anchored == address -> extend(playlist, slides)
            }
        }
    }

    /** FFmpeg opened [address]. The first segment of a sliding playlist anchors the timeline at zero. */
    fun opened(address: String) {
        synchronized(lock) {
            if (anchorPlaylist != null) return
            for ((key, playlist) in unanchored) {
                val index = playlist.segments.indexOfFirst { it.address == address }
                if (index < 0) continue
                anchorPlaylist = key
                unanchored.clear()
                val segments = playlist.segments
                var before = 0L
                for (i in 0 until index) before += segments[i].durationMicros
                var after = 0L
                for (i in index until segments.size) after += segments[i].durationMicros
                lastSequence = segments.last().sequence
                lastEndMicros = after
                firstStartMicros = -before
                lengthMicros = before + after
                sliding = true
                return
            }
        }
    }

    /** How far behind the edge a low-latency playlist asks to be played, in microseconds (#458). */
    private var holdBackMicros: Long? = null

    /** Takes the distance from the edge that a low-latency playlist asks for (#458). */
    fun holdBack(micros: Long) = synchronized(lock) { holdBackMicros = micros }

    /** The distance from the edge the stream asks for, while it has a window, or null (#458). */
    fun holdBack(): Long? = synchronized(lock) { holdBackMicros?.takeIf { sliding && anchorPlaylist != null } }

    /** The window from its oldest listed moment to its edge, or null for a stream that does not slide. */
    fun window(): LongRange? = synchronized(lock) {
        if (!sliding || anchorPlaylist == null) return@synchronized null
        minOf(firstStartMicros, lastEndMicros - lengthMicros)..lastEndMicros
    }

    private fun extend(playlist: DatedPlaylist, slides: Boolean) {
        if (!slides) {
            sliding = false
            return
        }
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
        var listed = 0L
        for (segment in segments) listed += segment.durationMicros
        firstStartMicros = end - listed
        lengthMicros = maxOf(lengthMicros, listed)
    }

    companion object {
        private const val MAX_PLAYLISTS = 16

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
            var fromEnd = 0L
            var count = 0
            for (index in segments.indices.reversed()) {
                fromEnd += segments[index].durationMicros
                count++
                // The segment that holds the moment, and one more: the playlist may have grown by a
                // segment since the window the target was read from.
                if (fromEnd > behindMicros) {
                    if (index > 0) count++
                    break
                }
            }
            return -count
        }
    }
}
