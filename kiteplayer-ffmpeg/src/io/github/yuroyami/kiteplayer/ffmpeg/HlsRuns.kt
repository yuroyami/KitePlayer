package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.network.HlsInit
import io.github.yuroyami.kiteplayer.network.HlsMediaPlaylist
import io.github.yuroyami.kiteplayer.network.HlsSegment

/*
 * The stream runs of an HLS stream (#621, #706).
 *
 * An inserted advertisement often has a map in another codec than the stream around it, after a
 * discontinuity. In MPEG-TS, which has no map, the program map of the part's first segment says the
 * same (#1020). FFmpeg's MP4 reader keeps the first map it reads, so segments under such a map
 * cannot play in the same open. The stream is therefore cut into stream runs: a run starts at a
 * discontinuity whose map cannot be written for the run's first map, and each run plays in an open
 * of its own. A run's key is "d" and the discontinuity sequence number of its first segment.
 *
 * Every playlist that FFmpeg reads is cut at the same numbers: the variant's, each audio rendition's
 * and each subtitle rendition's. A playlist that numbers its discontinuities otherwise is not cut.
 * It is served up to the map, and the stream ends there with an error.
 *
 * A live stream is cut again at each reload. A segment after a discontinuity is listed only once
 * every playlist FFmpeg reads lists that discontinuity, so the playlists stay cut at the same
 * numbers. The last run has no length until the run after it is listed. A playlist that plays past
 * a discontinuity without listing it never will, and the stream ends before that part (#1022).
 */

/**
 * One stream run of an HLS stream: its key, the discontinuity sequence numbers it holds, and its
 * length, or null for the last run of a live stream.
 */
internal class HlsRun(val key: String, val parts: LongRange, val durationMicros: Long?)

/**
 * The stream runs of an HLS stream, at least one, and whether its playlists disagree on where one
 * starts. The plan stops at the first disagreement, so the last run then holds the rest. [unmarked]
 * is true when a live playlist never marks the next discontinuity, so the last run ends the stream.
 */
internal class HlsRunPlan(val runs: List<HlsRun>, val apart: Boolean, val unmarked: Boolean)

/**
 * A playlist that FFmpeg reads, read whole, and whether a segment under [HlsInit] `map` can play
 * after the map `base`. [program] answers what an MPEG-TS segment carries, by its program map
 * (`HlsPrograms.kt`), or null where that is not known (#1020).
 */
internal class PlayedPlaylist(
    val playlist: HlsMediaPlaylist,
    val joins: (map: HlsInit, base: HlsInit) -> Boolean,
    val program: (HlsSegment) -> String? = { null },
)

/**
 * Cuts a stream whose playlists FFmpeg reads into stream runs. The first of [played] is the
 * variant's, which states the runs' lengths. A run starts at a discontinuity where the map of one
 * playlist cannot join that playlist's map at the start of the run. A [live] stream lists only the
 * parts that every playlist lists, and its last run holds them up to the last of those.
 */
internal fun planHlsRuns(played: List<PlayedPlaylist>, live: Boolean = false): HlsRunPlan {
    val lead = played[0].playlist.segments
    val listing = played.map { one -> one.playlist.segments.map { it.discontinuitySequence }.distinct() }.filter { it.isNotEmpty() }
    if (lead.isEmpty()) return HlsRunPlan(emptyList(), false, false)
    // A live window moves, so the playlists are compared where they all list parts.
    val low = if (live) listing.maxOf { it[0] } else Long.MIN_VALUE
    val high = if (live) listing.minOf { it.last() } else Long.MAX_VALUE
    val parts = listing[0].filter { it <= high }
    if (parts.isEmpty()) return HlsRunPlan(emptyList(), false, false)
    // Every playlist must number its parts as the variant's does before one can be cut.
    val shared = parts.filter { it >= low }
    val agree = listing.all { list -> list.filter { it in low..high } == shared }
    val bases = played.map { it.playlist.segments.firstOrNull()?.init }.toTypedArray()
    val programs = played.map { one -> one.playlist.segments.firstOrNull()?.let(one.program) }.toTypedArray()
    val runs = ArrayList<HlsRun>()
    var start = parts.first()
    var endMicros: Long? = null
    fun lengthOf(from: Long, until: Long) = lead.filter { it.discontinuitySequence in from until until }.sumOf { it.durationMicros }
    fun foreign(index: Int, map: HlsInit?): Boolean {
        val base = bases[index]
        return map != null && base != null && !map.sameBytes(base) && !played[index].joins(map, base)
    }
    // An MPEG-TS part whose program map differs from the run's first part's, as a picture that
    // changes codec on the same PID does: FFmpeg would keep the old codec for it (#1020).
    fun retyped(index: Int, segment: HlsSegment?): Boolean {
        val program = segment?.let(played[index].program) ?: return false
        val base = programs[index] ?: return false
        return program != base
    }
    plan@ for (part in parts) {
        val firsts = played.map { it.playlist.segments.firstOrNull { segment -> segment.discontinuitySequence == part } }
        if (part != start && firsts.indices.any { foreign(it, firsts[it]?.init) || retyped(it, firsts[it]) }) {
            // A live playlist's first segment may have lost its discontinuity tag with the segment before it.
            if (!agree || firsts.indices.any { val one = firsts[it]; one != null && !one.discontinuity && one !== played[it].playlist.segments[0] }) {
                endMicros = lengthOf(start, part)
                break@plan
            }
            runs += HlsRun("d$start", start until part, lengthOf(start, part))
            start = part
            for (index in played.indices) {
                bases[index] = firsts[index]?.init ?: bases[index]
                programs[index] = firsts[index]?.let(played[index].program) ?: programs[index]
            }
        }
        // A map inside a part, with no discontinuity before it, cannot start a run.
        for ((index, one) in played.withIndex()) {
            val stray = one.playlist.segments.filter { it.discontinuitySequence == part }.drop(1)
                .firstOrNull { foreign(index, it.init) } ?: continue
            endMicros = lead.filter { it.discontinuitySequence >= start && it.startMicros < stray.startMicros }.sumOf { it.durationMicros }
            break@plan
        }
    }
    val unmarked = live && endMicros == null && (1 until played.size).any { neverMarks(lead, played[it].playlist) }
    runs += when {
        unmarked -> HlsRun("d$start", start..high, lengthOf(start, high + 1))
        live && endMicros == null -> HlsRun("d$start", start..high, null)
        else -> HlsRun("d$start", start..Long.MAX_VALUE, endMicros ?: lengthOf(start, Long.MAX_VALUE))
    }
    return HlsRunPlan(runs, endMicros != null || unmarked, unmarked)
}

/**
 * True when [other], a live playlist, plays past the next discontinuity of the variant's segments
 * [lead] without listing it (#1022). A playlist that is only behind lists it at a later reload.
 * With program dates, a segment of [other] that starts at or after the discontinuity is past it.
 * Otherwise the live edges are compared: one read a reload earlier is short by about a segment, so a playlist that
 * is short by more than three of the longest segments never lists the discontinuity.
 */
internal fun neverMarks(lead: List<HlsSegment>, other: HlsMediaPlaylist): Boolean {
    val last = other.segments.lastOrNull()?.discontinuitySequence ?: return false
    val past = lead.filter { it.discontinuitySequence > last }
    val at = past.firstOrNull()?.dateMicros
    if (at != null && other.segments.any { (it.dateMicros ?: Long.MIN_VALUE) >= at }) return true
    return past.sumOf { it.durationMicros } > 3 * (lead + other.segments).maxOf { it.durationMicros }
}

/**
 * The media playlist [text] with only the segments whose discontinuity sequence number is in
 * [parts], or null when it keeps none or is not a media playlist. The window states its first
 * segment's media and discontinuity sequence numbers, the `EXT-X-MAP` and `EXT-X-KEY` in force
 * there, and every byte range's offset, so it reads as the whole playlist reads at those segments.
 * An `EXT-X-START` stays only when the window starts at the playlist's first segment. With
 * [fromStart] the window starts its playback at its first segment, and with [end] it ends.
 */
internal fun hlsWindow(text: String, parts: LongRange, end: Boolean = false, fromStart: Boolean = false): String? {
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
                        if (fromStart) out.append("#EXT-X-START:TIME-OFFSET=0\n") else if (!seen) start?.let { out.append(it).append('\n') }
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
    if (ended || end) out.append("#EXT-X-ENDLIST\n")
    return out.toString()
}

/** `n[@o]` of an `EXT-X-BYTERANGE`: the length, and the offset when it is stated. */
private fun byteRange(value: String): Pair<Long, Long?>? {
    val length = value.substringBefore('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null
    if ('@' !in value) return length to null
    return length to (value.substringAfter('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null)
}
