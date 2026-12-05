package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.HlsInit
import io.github.yuroyami.kiteplayer.network.HlsMediaPlaylist

/*
 * The stream runs of an HLS stream (#621, #706).
 *
 * An inserted advertisement often has a map in another codec than the stream around it, after a
 * discontinuity. FFmpeg's MP4 reader keeps the first map it reads, so segments under such a map
 * cannot play in the same open. The stream is therefore cut into stream runs: a run starts at a
 * discontinuity whose map cannot be written for the run's first map, and each run plays in an open
 * of its own. A run's key is "d" and the discontinuity sequence number of its first segment.
 *
 * Every playlist that FFmpeg reads is cut at the same numbers: the variant's, each audio rendition's
 * and each subtitle rendition's. A playlist that numbers its discontinuities otherwise is not cut.
 * It is served up to the map, and the stream ends there with an error.
 */

/** One stream run of an HLS stream: its key, the discontinuity sequence numbers it holds, and its length. */
internal class HlsRun(val key: String, val parts: LongRange, val durationMicros: Long)

/**
 * The stream runs of an HLS stream, at least one, and whether its playlists disagree on where one
 * starts. The plan stops at the first disagreement, so the last run then holds the rest.
 */
internal class HlsRunPlan(val runs: List<HlsRun>, val apart: Boolean)

/** A playlist that FFmpeg reads, read whole, and whether a segment under [HlsInit] `map` can play after the map `base`. */
internal class PlayedPlaylist(val playlist: HlsMediaPlaylist, val joins: (map: HlsInit, base: HlsInit) -> Boolean)

/**
 * Cuts a stream whose playlists FFmpeg reads into stream runs. The first of [played] is the
 * variant's, which states the runs' lengths. A run starts at a discontinuity where the map of one
 * playlist cannot join that playlist's map at the start of the run.
 */
internal fun planHlsRuns(played: List<PlayedPlaylist>): HlsRunPlan {
    val lead = played.first().playlist.segments
    if (lead.isEmpty()) return HlsRunPlan(emptyList(), false)
    fun partsOf(playlist: HlsMediaPlaylist) = playlist.segments.map { it.discontinuitySequence }.distinct()
    val parts = partsOf(played.first().playlist)
    // Every playlist must number its parts as the variant's does before one can be cut.
    val agree = played.all { it.playlist.segments.isEmpty() || partsOf(it.playlist) == parts }
    val bases = played.map { it.playlist.segments.firstOrNull()?.init }.toTypedArray()
    val runs = ArrayList<HlsRun>()
    var start = parts.first()
    var endMicros: Long? = null
    fun lengthOf(from: Long, until: Long) = lead.filter { it.discontinuitySequence in from until until }.sumOf { it.durationMicros }
    fun foreign(index: Int, map: HlsInit?): Boolean {
        val base = bases[index]
        return map != null && base != null && !map.sameBytes(base) && !played[index].joins(map, base)
    }
    plan@ for (part in parts) {
        val firsts = played.map { it.playlist.segments.firstOrNull { segment -> segment.discontinuitySequence == part } }
        if (part != start && firsts.indices.any { foreign(it, firsts[it]?.init) }) {
            if (!agree || firsts.any { it != null && !it.discontinuity }) {
                endMicros = lengthOf(start, part)
                break@plan
            }
            runs += HlsRun("d$start", start until part, lengthOf(start, part))
            start = part
            for (index in played.indices) bases[index] = firsts[index]?.init ?: bases[index]
        }
        // A map inside a part, with no discontinuity before it, cannot start a run.
        for ((index, one) in played.withIndex()) {
            val stray = one.playlist.segments.filter { it.discontinuitySequence == part }.drop(1)
                .firstOrNull { foreign(index, it.init) } ?: continue
            endMicros = lead.filter { it.discontinuitySequence >= start && it.startMicros < stray.startMicros }.sumOf { it.durationMicros }
            break@plan
        }
    }
    runs += HlsRun("d$start", start..Long.MAX_VALUE, endMicros ?: lengthOf(start, Long.MAX_VALUE))
    return HlsRunPlan(runs, endMicros != null)
}

/**
 * The media playlist [text] with only the segments whose discontinuity sequence number is in
 * [parts], or null when it keeps none or is not a media playlist. The window states its first
 * segment's media and discontinuity sequence numbers, the `EXT-X-MAP` and `EXT-X-KEY` in force
 * there, and every byte range's offset, so it reads as the whole playlist reads at those segments.
 * An `EXT-X-START` stays only when the window starts at the playlist's first segment.
 */
internal fun hlsWindow(text: String, parts: LongRange): String? {
    val out = StringBuilder(text.length)
    val lead = ArrayList<String>()
    var started = false
    var seen = false
    var kept = 0
    var sequence = 0L
    var part = 0L
    var ended = false
    var start: String? = null
    var key: String? = null
    var map: String? = null
    var mapKey: String? = null
    var range: Pair<Long, Long?>? = null
    val ends = HashMap<String, Long>()
    for (raw in text.removePrefix("﻿").lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        if (!started) {
            if (!line.startsWith("#EXTM3U")) return null
            started = true
            out.append(line).append('\n')
            continue
        }
        when {
            line.startsWith("#EXT-X-STREAM-INF") -> return null
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: return null
            line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> part = line.substringAfter(':').trim().toLongOrNull() ?: return null
            line.startsWith("#EXT-X-START:") -> start = line
            line == "#EXT-X-ENDLIST" -> ended = true
            line.startsWith("#EXT-X-BYTERANGE:") -> range = byteRange(line.substringAfter(':')) ?: return null
            line.startsWith("#EXT-X-MAP:") -> {
                map = line
                mapKey = key
                lead += line
            }
            line.startsWith("#EXT-X-KEY:") -> {
                key = line
                lead += line
            }
            line == "#EXT-X-DISCONTINUITY" -> {
                if (seen) part++
                lead += line
            }
            line.startsWith("#") -> if (seen || lead.isNotEmpty() || line.startsWith("#EXTINF") || line.startsWith("#EXT-X-PROGRAM-DATE-TIME")) lead += line else out.append(line).append('\n')
            else -> {
                val offset = range?.let { (length, at) -> (at ?: ends[line] ?: 0L).also { ends[line] = it + length } }
                if (part in parts) {
                    if (kept == 0) {
                        if (!seen) start?.let { out.append(it).append('\n') }
                        out.append("#EXT-X-MEDIA-SEQUENCE:").append(sequence).append('\n')
                        out.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(part).append('\n')
                        // The map is read under the key in force at its tag, and the segment under the one in force now.
                        map?.let { tag ->
                            mapKey?.let { out.append(it).append('\n') }
                            if (mapKey == null && key != null) out.append("#EXT-X-KEY:METHOD=NONE\n")
                            out.append(tag).append('\n')
                        }
                        key?.takeIf { it != mapKey || map == null }?.let { out.append(it).append('\n') }
                        lead.removeAll { it == "#EXT-X-DISCONTINUITY" || it.startsWith("#EXT-X-MAP:") || it.startsWith("#EXT-X-KEY:") }
                    }
                    for (tag in lead) out.append(tag).append('\n')
                    range?.let { out.append("#EXT-X-BYTERANGE:").append(it.first).append('@').append(offset).append('\n') }
                    out.append(line).append('\n')
                    kept++
                }
                lead.clear()
                seen = true
                sequence++
                range = null
            }
        }
    }
    if (kept == 0) return null
    if (ended) out.append("#EXT-X-ENDLIST\n")
    return out.toString()
}

/** `n[@o]` of an `EXT-X-BYTERANGE`: the length, and the offset when it is stated. */
private fun byteRange(value: String): Pair<Long, Long?>? {
    val length = value.substringBefore('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null
    if ('@' !in value) return length to null
    return length to (value.substringAfter('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null)
}
