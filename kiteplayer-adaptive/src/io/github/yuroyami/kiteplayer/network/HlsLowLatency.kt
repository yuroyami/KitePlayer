@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.math.roundToLong
import kotlin.native.HiddenFromObjC

/*
 * Low-latency HLS (#458), read in Kotlin so FFmpeg keeps reading an ordinary playlist.
 *
 * FFmpeg's HLS reader reads none of the low-latency tags, and a patch to it would fork from
 * upstream. A live media playlist that carries `EXT-X-PART` and `CAN-BLOCK-RELOAD=YES` is therefore
 * served to FFmpeg as a playlist of short segments, each one a part:
 *
 * - Each part becomes a segment of the served playlist, with a sequence number of its own that never
 *   changes. A segment that the playlist first listed whole stays one segment; one that it first
 *   listed in parts stays in parts, after it is complete too. When a reload lists it whole after
 *   the player missed its last parts, the rest of it is one more segment, at an address of the
 *   player's own that [HlsLowLatencyPlaylist.rest] explains (#1196).
 * - The served `EXT-X-TARGETDURATION` is the part target, rounded up, and FFmpeg reloads a live
 *   playlist after the length of its last segment, so it reloads at the part cadence.
 * - Each reload asks the server to hold its answer until the next part exists, with `_HLS_msn` and
 *   `_HLS_part` ([reload]).
 * - The part that `EXT-X-PRELOAD-HINT` names is fetched as soon as the playlist names it ([hint]),
 *   and that response is the part when FFmpeg asks for it, so no part is fetched twice.
 * - The served playlist starts as far from its end as `PART-HOLD-BACK` asks, through an
 *   `EXT-X-START` that FFmpeg reads, as it reads one in any live playlist (#627). Without it the
 *   start is three part targets from the end, the least the RFC allows. The offset falls just
 *   inside the part that starts that far back, so FFmpeg starts there and not one part early.
 *
 * Delta updates (`_HLS_skip`) and rendition reports are not asked for. A playlist without the
 * tags is not read here, and reaches FFmpeg as it always did.
 */

/**
 * The part of a whole segment that comes after [parts], the ones the player had seen when a pause
 * or a slow network made it miss the others (#1196). A packager's whole segment is its parts, one
 * after the other, so the rest begins after as many bytes as they have together.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsSegmentRest(
    /** The address of the whole segment. */
    public val segment: String,
    /** The address of each part before the rest, and its length in bytes when the playlist stated one. */
    public val parts: List<Pair<String, Long?>>,
    /** Where the whole segment begins in its file. */
    public val offset: Long,
    /** The length of the whole segment, or null when it runs to the end of its file. */
    public val length: Long?,
)

/**
 * The low-latency form of one live media playlist, read again at each reload (#458). See the note
 * at the top of this file.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsLowLatencyPlaylist {
    /** A part of a segment: its address, resolved, its length in seconds as written, and its bytes when it names a range. */
    private class Part(val address: String, val duration: String, val length: Long?, val offset: Long?, val gap: Boolean)

    /** How a segment is served: whole, or in its parts, decided when it is first read. */
    private enum class Form { WHOLE, PARTS }

    private val forms = HashMap<Long, Form>()

    /** The parts read of each segment served in parts, kept after the playlist lists the segment whole. */
    private val partsOf = HashMap<Long, MutableList<Part>>()

    /** The served sequence number of each segment served whole, by its own number. */
    private val wholeNumbers = HashMap<Long, Long>()

    /** The served sequence number of each segment's first part, by the segment's own number. */
    private val partNumbers = HashMap<Long, Long>()

    /** The rests served of segments whose last parts were missed, by the address each is served at (#1196). */
    private val rests = HashMap<String, HlsSegmentRest>()

    /** The segments whose rest cannot be served, so what follows them is marked as a jump (#1196). */
    private val cut = HashSet<Long>()

    private var next = 0L
    private var lowLatency = false

    private var nextReload: String? = null
    private var nextHint: String? = null

    /**
     * Reads [text], the playlist as the server sent it from [base], and answers the playlist FFmpeg
     * is given: absolute addresses, a part for each segment. Null when [text] is not a blocking
     * low-latency playlist and no read before it was one, so it reaches FFmpeg as sent.
     */
    public fun read(text: String, base: String): String? {
        val lines = text.removePrefix("\uFEFF").lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.firstOrNull()?.startsWith("#EXTM3U") != true) return null
        val control = lines.firstOrNull { it.startsWith("#EXT-X-SERVER-CONTROL:") }?.let { parseHlsAttributes(it.substringAfter(':')) }
        val partTarget = lines.firstOrNull { it.startsWith("#EXT-X-PART-INF:") }
            ?.let { parseHlsAttributes(it.substringAfter(':'))["PART-TARGET"]?.toDoubleOrNull() }
            ?.takeIf { it.isFinite() && it > 0.0 }
        if (!lowLatency && (partTarget == null || control?.get("CAN-BLOCK-RELOAD") != "YES")) return null
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) return null
        lowLatency = true

        // The header, kept as written, less what is written again below.
        val header = ArrayList<String>()
        // Each segment: its own number, the tags before it, its EXTINF and range, its address, and its parts.
        class Read(
            val number: Long, val tags: List<String>, val info: String?, val range: String?, val address: String?, val parts: List<Part>,
            /** The length and the offset of a segment that is a part of its file. */
            val bytes: Pair<Long, Long>?,
            /** Whether the whole segment is encrypted as one, so no part of it can be read alone. */
            val encrypted: Boolean,
        ) {
            val seconds: Double? get() = info?.removePrefix("#EXTINF:")?.substringBefore(',')?.trim()?.toDoubleOrNull()
        }
        val read = ArrayList<Read>()
        var sequence = 0L
        var ended = false
        var tags = ArrayList<String>()
        var parts = ArrayList<Part>()
        var info: String? = null
        var range: String? = null
        var hint: String? = null
        // Where the last part of each address ended, for a part range that states no offset.
        val partEnds = HashMap<String, Long>()
        var rangeEnd = 0L
        var encrypted = false
        var started = false
        for (line in lines.drop(1)) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: return null
                line.startsWith("#EXT-X-SKIP:") ->
                    sequence += parseHlsAttributes(line.substringAfter(':'))["SKIPPED-SEGMENTS"]?.toLongOrNull() ?: return null
                line.startsWith("#EXT-X-TARGETDURATION:") || line.startsWith("#EXT-X-START:") ||
                    line.startsWith("#EXT-X-SERVER-CONTROL:") || line.startsWith("#EXT-X-PART-INF:") ||
                    line.startsWith("#EXT-X-RENDITION-REPORT:") -> Unit
                line.startsWith("#EXT-X-PRELOAD-HINT:") -> {
                    val attributes = parseHlsAttributes(line.substringAfter(':'))
                    if (attributes["TYPE"] == "PART" && attributes["BYTERANGE-START"] == null) {
                        hint = attributes["URI"]?.let { Playlists.resolve(base, it) }
                    }
                }
                line.startsWith("#EXT-X-PART:") -> {
                    started = true
                    val attributes = parseHlsAttributes(line.substringAfter(':'))
                    val address = Playlists.resolve(base, attributes["URI"] ?: return null)
                    val duration = attributes["DURATION"]?.takeIf { it.toDoubleOrNull() != null } ?: return null
                    val bytes = attributes["BYTERANGE"]?.let { value ->
                        val (length, stated) = parseHlsByteRange(value) ?: return null
                        val offset = stated ?: partEnds[address] ?: 0L
                        partEnds[address] = offset + length
                        length to offset
                    }
                    parts += Part(address, duration, bytes?.first, bytes?.second, attributes["GAP"] == "YES")
                }
                line.startsWith("#EXTINF:") -> { started = true; info = line }
                line.startsWith("#EXT-X-BYTERANGE:") -> range = line
                line == "#EXT-X-ENDLIST" -> ended = true
                line.startsWith("#EXT-X-VERSION:") || line.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") ||
                    line.startsWith("#EXT-X-PLAYLIST-TYPE:") || line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") ->
                    if (!started && read.isEmpty()) header += line else tags += line
                // A map or a key names its address against the playlist's, which FFmpeg is not given.
                line.startsWith("#EXT-X-MAP:") || line.startsWith("#EXT-X-KEY:") -> {
                    if (line.startsWith("#EXT-X-KEY:")) encrypted = parseHlsAttributes(line.substringAfter(':'))["METHOD"] == "AES-128"
                    tags += resolvedUri(line, base)
                }
                line.startsWith("#") -> tags += line
                else -> {
                    val bytes = range?.substringAfter(':')?.let(::parseHlsByteRange)?.let { (length, stated) ->
                        val offset = stated ?: rangeEnd
                        rangeEnd = offset + length
                        length to offset
                    }
                    read += Read(sequence, tags, info, range, Playlists.resolve(base, line), parts, bytes, encrypted)
                    sequence++
                    tags = ArrayList()
                    parts = ArrayList()
                    info = null
                    range = null
                }
            }
        }
        // The segment still being made, when its first parts are out.
        if (parts.isNotEmpty()) read += Read(sequence, tags, null, null, null, parts, null, encrypted)

        // Each segment keeps the form and the numbers it was given when first read.
        for (segment in read) {
            val form = forms.getOrPut(segment.number) { if (segment.parts.isEmpty()) Form.WHOLE else Form.PARTS }
            if (form == Form.WHOLE) {
                wholeNumbers.getOrPut(segment.number) { next++ }
                continue
            }
            val known = partsOf.getOrPut(segment.number) { ArrayList() }
            for (index in known.size until segment.parts.size) known += segment.parts[index]
            // Listed whole with no parts: the ones that came after the last read were never seen.
            val whole = segment.address
            val missed = (segment.seconds ?: 0.0) - known.sumOf { it.duration.toDoubleOrNull() ?: 0.0 }
            if (whole != null && segment.parts.isEmpty() && known.isNotEmpty() && missed > MISSED_SECONDS && segment.number !in cut) {
                if (segment.encrypted) {
                    cut += segment.number
                } else {
                    val address = "$whole#kite-rest-${known.size}"
                    val offset = segment.bytes?.second ?: 0L
                    rests[address] = HlsSegmentRest(whole, known.map { it.address to it.length }, offset, segment.bytes?.first)
                    known += Part(address, ((missed * 1_000_000).roundToLong() / 1_000_000.0).toString(), null, null, false)
                }
            }
            if (segment.number !in partNumbers && known.isNotEmpty()) {
                partNumbers[segment.number] = next
            }
            val first = partNumbers[segment.number] ?: continue
            next = maxOf(next, first + known.size)
        }
        val oldest = read.firstOrNull()?.number
        if (oldest != null) {
            for (gone in partsOf.keys.filter { it < oldest }) partsOf[gone].orEmpty().forEach { rests.remove(it.address) }
            cut.removeAll { it < oldest - 1 }
            forms.keys.removeAll { it < oldest }
            partsOf.keys.removeAll { it < oldest }
            wholeNumbers.keys.removeAll { it < oldest }
            partNumbers.keys.removeAll { it < oldest }
        }

        val out = StringBuilder(text.length + 256)
        out.append("#EXTM3U\n")
        header.forEach { out.append(it).append('\n') }
        out.append("#EXT-X-TARGETDURATION:").append(kotlin.math.ceil(partTarget ?: 1.0).toLong().coerceAtLeast(1)).append('\n')
        val firstNumber = read.firstOrNull()?.let { wholeNumbers[it.number] ?: partNumbers[it.number] } ?: next
        out.append("#EXT-X-MEDIA-SEQUENCE:").append(firstNumber).append('\n')
        val body = StringBuilder(text.length + 256)
        // The length of each unit served, a whole segment or a part, in order.
        val lengths = ArrayList<Double>()
        for (segment in read) {
            if (segment.number - 1 in cut && "#EXT-X-DISCONTINUITY" !in segment.tags) body.append("#EXT-X-DISCONTINUITY\n")
            segment.tags.forEach { body.append(it).append('\n') }
            if (forms[segment.number] == Form.WHOLE) {
                segment.info?.let { body.append(it).append('\n') }
                segment.range?.let { body.append(it).append('\n') }
                body.append(segment.address).append('\n')
                lengths += segment.seconds ?: 0.0
                continue
            }
            for (part in partsOf[segment.number].orEmpty()) {
                body.append("#EXTINF:").append(part.duration).append(",\n")
                if (part.length != null) body.append("#EXT-X-BYTERANGE:").append(part.length).append('@').append(part.offset).append('\n')
                if (part.gap) body.append("#EXT-X-GAP\n")
                body.append(part.address).append('\n')
                lengths += part.duration.toDoubleOrNull() ?: 0.0
            }
        }
        if (!ended) {
            val holdBack = control?.get("PART-HOLD-BACK")?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: (3 * (partTarget ?: 1.0))
            out.append("#EXT-X-START:TIME-OFFSET=-").append(startOffset(lengths, holdBack)).append('\n')
        }
        out.append(body)
        if (ended) out.append("#EXT-X-ENDLIST\n")

        // The next reload waits for the part after the newest one read.
        val last = read.lastOrNull()
        nextReload = when {
            ended || last == null -> null
            last.address == null -> "_HLS_msn=${last.number}&_HLS_part=${last.parts.size}"
            else -> "_HLS_msn=${last.number + 1}&_HLS_part=0"
        }
        nextHint = if (ended) null else hint
        return out.toString()
    }

    /**
     * The query a reload adds to the playlist's address so the server holds its answer until the
     * part after the newest one read exists, as `_HLS_msn=12&_HLS_part=3`, or null before a
     * low-latency read or once the playlist has ended.
     */
    public val reload: String? get() = nextReload

    /**
     * The address of the part `EXT-X-PRELOAD-HINT` named in the newest read, or null when it named
     * none, or named a byte range, which is fetched when FFmpeg asks for it.
     */
    public val hint: String? get() = nextHint

    /** What [address] stands for when it is the rest of a segment whose last parts were missed (#1196), or null. */
    public fun rest(address: String): HlsSegmentRest? = rests[address]

    private companion object {
        /** Parts that add up to this much less than their segment were not all seen; less is their rounding. */
        const val MISSED_SECONDS = 0.01
    }
}

/**
 * How far before the end of a playlist of units [lengths] long FFmpeg is to start, in seconds, for a
 * start [holdBack] or a little more from the end: half a millisecond after the start of the newest
 * unit that far back. FFmpeg starts at the unit that holds the offset, so an offset on a boundary
 * would start a whole unit early or late as the sum of the lengths happened to round.
 */
private fun startOffset(lengths: List<Double>, holdBack: Double): String {
    var fromEnd = 0.0
    for (index in lengths.indices.reversed()) {
        fromEnd += lengths[index]
        // A thousandth of a second covers lengths written to six places, which add up short.
        if (fromEnd >= holdBack - 0.001) break
    }
    val offset = if (fromEnd >= holdBack - 0.001) fromEnd - 0.0005 else holdBack
    return ((offset * 1_000_000).roundToLong() / 1_000_000.0).toString()
}

/** [line] with its `URI` attribute resolved against [base]. */
private fun resolvedUri(line: String, base: String): String {
    val at = line.indexOf("URI=\"")
    if (at < 0) return line
    val from = at + 5
    val to = line.indexOf('"', from)
    if (to < 0) return line
    return line.substring(0, from) + Playlists.resolve(base, line.substring(from, to)) + line.substring(to)
}
