package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.parseProgramDateTimeMicros
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.math.abs
import kotlin.time.Instant
import kotlin.time.TimeSource

/**
 * Lets a live stream go on when its encoder starts its playlist again from a lower number (#1890).
 *
 * FFmpeg waits for a segment with a number higher than the last one, which such a playlist reaches after
 * hours or never. So the numbers of the new list go on after those of the old one here, behind a
 * discontinuity, and it is played from a few segments before its end. Everything after this reader sees
 * one stream whose numbers only rise.
 *
 * The segments of the old list stay in front of the new ones and leave one by one, as in any live list.
 * FFmpeg finds the place of the new ones by the lengths of what stands before them, and a list that lost
 * all its old segments at once put the sound of a stream at another place than its picture.
 *
 * Every variant starts again by the same step, because the variants of a stream are matched by their numbers.
 * An encoder that stops can write one more segment of the sound than of the picture, so a sound or subtitle
 * playlist goes on after its own last number. The discontinuity has one number in all of them, by which
 * FFmpeg moves the sound and the picture behind it by the same time. That is where the longest of them ended:
 * the last old segment of a shorter one is listed as long as what it lacks, so nothing goes back in time.
 *
 * A low-latency playlist is left as it is: its requests name its numbers.
 */
internal class HlsContinuity(
    private val elapsedMicros: () -> Long = TimeSource.Monotonic.markNow().let { began -> { began.elapsedNow().inWholeMicroseconds } },
) {
    /** Told the address of the playlist that a restart was found in, once for each restart. */
    var onRestart: (String) -> Unit = {}

    /** The addresses of the sound and subtitle playlists. */
    var renditions: Set<String> = emptySet()

    /** How the numbers of a list that started again are moved: its segments from [joinRaw] on play. */
    private class Shift(
        val joinRaw: Long,
        val sequence: Long,
        val discontinuity: Long,
        val lastRawBefore: Long,
        val atMicros: Long,
        /** The lengths of the last segments before the restart, by number, in the list that had the most of them. */
        val lastLengths: Map<Long, Long>,
        /** Found in a sound or subtitle list, whose numbers can be far from those of the variants. */
        val byRendition: Boolean,
    ) {
        /** The newest number that a playlist with this step gave. */
        var newestRaw = -1L

        /** What the numbers of every variant are raised by, once one was. */
        var variantStep: Long? = null
    }

    /** What was last served of one playlist. */
    private class Served {
        var shift: Shift? = null

        /** What a number of the server's list is raised by. */
        var step = 0L
        var lastRaw = -1L
        var text = ""

        /** When it was read last, and how often it is read. */
        var readAt = 0L
        var everyMicros = 0L

        /** The segments by the number they are served under, oldest first. */
        val history = LinkedHashMap<Long, PlacedSegment>()

        /** The number of the first segment served. */
        var front = 0L

        /** The addresses by number, as the server gave them. */
        val known = LinkedHashMap<Long, String>()

        /** Since when the server gives a list that is older than the one before, or null. */
        var olderSince: Long? = null

        val last: PlacedSegment? get() = history.values.lastOrNull()
    }

    private val lock = SynchronizedObject()
    private val served = HashMap<String, Served>()
    private var lastShift: Shift? = null

    /** The playlist [text] that the server gave at [address], as the stream goes on with it. */
    fun read(address: String, text: String): String {
        val list = RawPlaylist.of(text) ?: return text
        var restarted = false
        val out = synchronized(lock) {
            val before = served[address]
            // An encoder that starts has no segment yet.
            if (list.segments.isEmpty()) return before?.text ?: text
            val lastRaw = list.segments.last().sequence
            val state = before ?: Served().also { served[address] = it }
            val alone = address in renditions
            val latest = lastShift?.takeIf { it !== state.shift }
            if (latest != null && fits(latest, list, state, alone)) {
                // A list that ended before the join waits until it has a segment to play.
                if (before != null && lastRaw < latest.joinRaw) return state.text
                state.moveTo(latest, alone)
            } else if (before != null && lastRaw < state.lastRaw) {
                if (!isRestart(list, state)) return state.text
                val shift = restart(list, state, alone)
                // One that counts by itself says nothing of the others.
                if (latest == null || !alone) lastShift = shift
                restarted = true
                state.moveTo(shift, alone)
            }
            state.olderSince = null
            state.readAt = elapsedMicros()
            state.everyMicros = list.targetMicros
            take(list, state, first = before == null)
            state.text = if (state.shift == null) text else list.written(state.history.values.filter { it.number >= state.front })
            state.lastRaw = lastRaw
            state.shift?.let { it.newestRaw = maxOf(it.newestRaw, lastRaw) }
            for (segment in list.segments) state.known[segment.sequence] = segment.address
            while (state.known.size > KNOWN_SEGMENTS) state.known.remove(state.known.keys.first())
            state.text
        }
        if (restarted) onRestart(address)
        return out
    }

    private fun Served.moveTo(next: Shift, alone: Boolean) {
        shift = next
        val own = last?.let { it.number + 1 - next.joinRaw }
        val variants = next.variantStep ?: served.filterKeys { it !in renditions }.values
            .mapNotNull { variant -> variant.last?.takeIf { variant.shift !== next || variant === this }?.let { it.number + 1 - next.joinRaw } }
            .maxOrNull() ?: next.sequence
        // One that was not read for long goes where the others are, but its numbers never fall.
        val goesOn = own != null && next.atMicros - readAt <= everyMicros * SEGMENTS_BEHIND
        step = when {
            own == null -> variants
            alone -> if (goesOn) own else maxOf(own, variants)
            next.variantStep == null -> if (goesOn) own else variants
            // Another variant said the step, which can only be kept when both count alike.
            else -> if (own > variants + SEGMENTS_BEHIND) own else variants
        }
        if (!alone && next.variantStep == null) next.variantStep = step
        last?.let { old ->
            val missing = next.lastLengths.filterKeys { it > old.number && old.number in next.lastLengths }
            if (missing.isNotEmpty()) {
                history[old.number] = PlacedSegment(old.number, old.discontinuity, old.segment, old.carried, old.segment.micros + missing.values.sum())
            }
        }
        // Those that the new ones take the numbers of are not listed again.
        history.keys.removeAll { it >= next.joinRaw + step }
        known.clear()
        lastRaw = -1L
    }

    /**
     * Whether [list] started again together with the playlist that [shift] was made for: its numbers lie
     * closer to those since the restart than to those before, and what it lists was not there before.
     */
    private fun fits(shift: Shift, list: RawPlaylist, state: Served, alone: Boolean): Boolean {
        val lastRaw = list.segments.last().sequence
        // Only a cache still has a list from before, and not for long. The new numbers pass the old ones later.
        val oldOnesLeft = elapsedMicros() - shift.atMicros < OLD_LISTS_MICROS
        // One that never started again counts on from there, as the numbers that are served do.
        val before = when {
            // A sound that started again says nothing of the variants while they run on.
            !alone && shift.byRendition && shift.variantStep == null ->
                served.filterKeys { it !in renditions }.values.maxOfOrNull { it.lastRaw }?.takeIf { it >= 0 } ?: shift.lastRawBefore
            oldOnesLeft -> shift.lastRawBefore
            else -> shift.newestRaw + (shift.variantStep ?: shift.sequence)
        }
        if (abs(lastRaw - shift.newestRaw) > abs(lastRaw - before)) return false
        if (list.segments.any { state.known[it.sequence]?.let(::plain) == plain(it.address) }) return false
        val last = state.last?.number ?: return true
        // A sound list can have numbers of its own, which say nothing of the join.
        if (lastRaw < shift.joinRaw) return lastRaw < state.lastRaw && lastRaw + SEGMENTS_BEHIND >= shift.joinRaw
        return alone || lastRaw + (shift.variantStep ?: return true) > last
    }

    /**
     * Whether [list], whose numbers lie behind, is a new start. A delivery network can give an old list
     * for one reload, with segments that were there or that left before the open. One that stays behind is
     * no such list.
     */
    private fun isRestart(list: RawPlaylist, state: Served): Boolean {
        val segments = list.segments
        // The query of an address can hold a token that changes with each reload.
        if (segments.any { segment -> state.known[segment.sequence]?.let { plain(it) != plain(segment.address) } == true }) return true
        if (segments.last().sequence + segments.size < state.known.keys.min()) return true
        val now = elapsedMicros()
        val since = state.olderSince ?: now.also { state.olderSince = it }
        return now - since >= list.targetMicros
    }

    private fun plain(address: String) = address.substringBefore('?')

    private fun restart(list: RawPlaylist, state: Served, alone: Boolean): Shift {
        val segments = list.segments
        // A byte range with no offset goes on from the one before it, so none is left out then.
        val from = if (segments.any { it.leansOnTheOneBefore }) 0 else maxOf(0, segments.size - SEGMENTS_BEHIND)
        val join = segments[from]
        val last = checkNotNull(state.last)
        return Shift(join.sequence, last.number + 1 - join.sequence, last.discontinuity + 1 - join.discontinuity, state.lastRaw, elapsedMicros(), lengthsNear(last.number), alone)
    }

    /** The lengths of the last segments of the playlist that went on longest, of those that end near [number]. */
    private fun lengthsNear(number: Long): Map<Long, Long> =
        served.values.filter { list -> list.last?.let { abs(it.number - number) <= SEGMENTS_BEHIND } == true }
            .maxByOrNull { checkNotNull(it.last).number }?.history?.values.orEmpty()
            .toList().takeLast(2 * SEGMENTS_BEHIND + 1).associate { it.number to it.segment.micros }

    /** Takes the segments of [list] into the history of [state], and moves its front on. */
    private fun take(list: RawPlaylist, state: Served, first: Boolean) {
        val shift = state.shift
        // One that is read for the first time and ends before the join is served as far as it goes.
        val kept = if (shift == null) list.segments else list.segments.filter { it.sequence >= shift.joinRaw }.ifEmpty { list.segments }
        val offset = state.step
        val lastBefore = state.last?.number
        // A list that numbers no discontinuity counts them anew once its tag has left.
        val known = kept.firstNotNullOfOrNull { segment -> state.history[segment.sequence + offset]?.let { it.discontinuity - segment.discontinuity } }
        val parts = known ?: shift?.discontinuity ?: 0L
        var carried = if (shift != null && kept.firstOrNull()?.sequence == shift.joinRaw) list.leftBefore(shift.joinRaw) else emptyList()
        for (segment in kept) {
            val number = segment.sequence + offset
            val old = state.history[number]
            state.history[number] = PlacedSegment(number, old?.discontinuity ?: (segment.discontinuity + parts), segment, old?.carried ?: carried, old?.micros)
            carried = emptyList()
        }
        val rawFront = kept.firstOrNull()?.let { it.sequence + offset }
        if (rawFront != null) {
            val added = kept.count { it.sequence + offset > (lastBefore ?: -1L) }
            state.front = if (shift == null || first) rawFront else minOf(rawFront, state.front + if (rawFront > (lastBefore ?: -1L)) 0 else added + 1)
            // A list that was not read for long has a hole behind its segments.
            var whole = rawFront
            while (whole - 1 >= state.front && whole - 1 in state.history) whole--
            state.front = whole
        }
        while (state.history.size > KNOWN_SEGMENTS || state.history.isNotEmpty() && state.history.keys.first() < state.front) state.history.remove(state.history.keys.first())
    }

    private companion object {
        /** How many segments before its end the new list is played from, as FFmpeg does at a start. */
        const val SEGMENTS_BEHIND = 3

        /** How long after a restart a cache can still give a list from before it. */
        const val OLD_LISTS_MICROS = 60_000_000L

        /** More than any window that a server lists, but for one of hours, which is served from this far back. */
        const val KNOWN_SEGMENTS = 10_000
    }
}

/**
 * A [segment] as it is served: under [number], in the part [discontinuity], with the lines [carried] over from
 * segments left out before it, and listed as [micros] long when that is not null.
 */
private class PlacedSegment(
    val number: Long,
    val discontinuity: Long,
    val segment: RawPlaylist.Segment,
    val carried: List<String>,
    val micros: Long? = null,
)

/** A live media playlist by its segments, as the server wrote it. */
private class RawPlaylist(private val head: List<String>, val segments: List<Segment>, private val tail: List<String>, val targetMicros: Long) {

    class Segment(
        val sequence: Long,
        /** The number of its discontinuity, counted from the playlist's own first one. */
        val discontinuity: Long,
        val startsDiscontinuity: Boolean,
        val keys: List<String>,
        val map: String?,
        /** The keys that stand before [map]. */
        val mapKeys: List<String>,
        /** Its other lines, its address the last. */
        val lines: List<String>,
        val address: String,
    ) {
        val micros: Long
            get() = lines.firstOrNull { it.startsWith("#EXTINF:") }?.substringAfter(':')?.substringBefore(',')?.trim()?.toDoubleOrNull()
                ?.let { (it * 1_000_000).toLong() } ?: 0L
        val leansOnTheOneBefore: Boolean get() = lines.any { it.startsWith("#EXT-X-BYTERANGE:") && '@' !in it }
    }

    /** What the segments before number [joinRaw] say of those after them: the date, and the ranges of dates. */
    fun leftBefore(joinRaw: Long): List<String> {
        val left = segments.filter { it.sequence < joinRaw }
        val join = segments.firstOrNull { it.sequence == joinRaw } ?: return emptyList()
        var date: Long? = null
        for (segment in left) {
            segment.lines.firstOrNull { it.startsWith(DATE) }?.let { date = parseProgramDateTimeMicros(it.substringAfter(':')) }
            date = date?.plus(segment.micros)
        }
        val from = date?.takeIf { !join.startsDiscontinuity && join.lines.none { line -> line.startsWith(DATE) } }
        return left.flatMap { segment -> segment.lines.filter { it.startsWith("#EXT-X-DATERANGE:") } } +
            listOfNotNull(from?.let { DATE + Instant.fromEpochMilliseconds(it / 1_000) })
    }

    /** A list of [placed] with the tags of this one. */
    fun written(placed: List<PlacedSegment>): String = buildString {
        head.forEach { appendLine(it) }
        val first = placed.firstOrNull() ?: return@buildString
        appendLine("#EXT-X-MEDIA-SEQUENCE:${first.number}")
        appendLine("#EXT-X-DISCONTINUITY-SEQUENCE:${first.discontinuity}")
        var part = first.discontinuity
        var keys = emptyList<String>()
        fun use(wanted: List<String>) {
            if (wanted == keys) return
            if (wanted.isEmpty()) appendLine("#EXT-X-KEY:METHOD=NONE") else wanted.forEach { appendLine(it) }
            keys = wanted
        }
        var map: String? = null
        for (one in placed) {
            val segment = one.segment
            while (part < one.discontinuity) {
                appendLine("#EXT-X-DISCONTINUITY")
                part++
            }
            if (segment.map != null && segment.map != map) {
                use(segment.mapKeys)
                appendLine(segment.map)
                map = segment.map
            }
            use(segment.keys.map { statingIv(it, segment.sequence) })
            one.carried.forEach { appendLine(it) }
            for (line in segment.lines) {
                val length = one.micros?.takeIf { line.startsWith("#EXTINF:") }
                appendLine(if (length == null) line else "#EXTINF:${length / 1_000_000}.${(length % 1_000_000).toString().padStart(6, '0')},")
            }
        }
        tail.forEach { appendLine(it) }
    }

    /** The [key] line with its IV. The number of a segment is its IV when the line names none, and its number changed. */
    private fun statingIv(key: String, sequence: Long): String {
        val said = parseHlsAttributes(key.substringAfter(':'))
        val counts = said["METHOD"] == "AES-128" || said["METHOD"] == "SAMPLE-AES"
        return if (!counts || said["IV"] != null) key else "$key,IV=0x${sequence.toString(16).padStart(32, '0')}"
    }

    companion object {
        private const val DATE = "#EXT-X-PROGRAM-DATE-TIME:"

        /** The tags that belong to the whole list and are written before its first segment. */
        private val HEAD = listOf(
            "#EXTM3U", "#EXT-X-VERSION", "#EXT-X-TARGETDURATION", "#EXT-X-INDEPENDENT-SEGMENTS", "#EXT-X-START", "#EXT-X-ALLOW-CACHE",
            "#EXT-X-DEFINE", "#EXT-X-SERVER-CONTROL",
        )

        /** The tags of a list that must keep its numbers, or that is no list of a sliding live stream. */
        private val LEFT_ALONE = listOf("#EXT-X-STREAM-INF", "#EXT-X-MEDIA:", "#EXT-X-PLAYLIST-TYPE", "#EXT-X-PART", "#EXT-X-SKIP", "#EXT-X-PRELOAD-HINT", "CAN-BLOCK-RELOAD=YES")

        /** [text] as a playlist that can start again, or null. */
        fun of(text: String): RawPlaylist? {
            if (LEFT_ALONE.any { it in text } || "#EXT-X-TARGETDURATION:" !in text) return null
            val head = ArrayList<String>()
            val segments = ArrayList<Segment>()
            var sequence = 0L
            var discontinuity = 0L
            var target = 0.0
            var starts = false
            var keys = emptyList<String>()
            var newKeys = ArrayList<String>()
            var map: String? = null
            var mapKeys = emptyList<String>()
            var lines = ArrayList<String>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.isEmpty() -> Unit
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> discontinuity = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    line == "#EXT-X-DISCONTINUITY" -> starts = true
                    line.startsWith("#EXT-X-KEY:") -> newKeys += line
                    line.startsWith("#EXT-X-MAP:") -> {
                        map = line
                        mapKeys = newKeys.ifEmpty { keys }.toList()
                    }
                    segments.isEmpty() && HEAD.any { line.removePrefix("\uFEFF").startsWith(it) } -> {
                        if (line.startsWith("#EXT-X-TARGETDURATION:")) target = line.substringAfter(':').trim().toDoubleOrNull() ?: 0.0
                        head += line
                    }
                    line.startsWith("#") -> lines += line
                    else -> {
                        if (starts) discontinuity++
                        if (newKeys.isNotEmpty()) keys = newKeys
                        newKeys = ArrayList()
                        lines += line
                        segments += Segment(sequence++, discontinuity, starts, keys, map, mapKeys, lines, line)
                        lines = ArrayList()
                        starts = false
                    }
                }
            }
            return RawPlaylist(head, segments, lines, (target * 1_000_000).toLong())
        }
    }
}

/** [reader], with each playlist that it opens as [continuity] goes on with it. Every other byte passes through. */
internal class HlsContinuingReader(private val reader: MediaIo, private val continuity: HlsContinuity) : MediaIo by reader {

    override suspend fun openRelated(uri: String): MediaIo? = reader.openRelated(uri)?.let { Continued(it, uri) }

    /** [upstream], opened whole at [address], or the playlist it turns out to be. */
    private inner class Continued(private val upstream: MediaIo, private val address: String) : MediaIo by upstream {
        private var from: MediaIo? = null

        override val size: Long? get() = (from ?: upstream).size

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            val source = from ?: run {
                val sniffed = SniffedMediaIo.sniff(upstream, HLS_SNIFF_BYTES)
                if (startsLikeHls(sniffed.head)) {
                    val bytes = readPlaylist(sniffed, address)
                    val text = bytes.decodeToString()
                    val out = continuity.read(address, text)
                    BytesMediaIo(if (out === text) bytes else out.encodeToByteArray(), null)
                } else {
                    sniffed
                }
            }.also { from = it }
            return source.read(into, offset, length)
        }

        override suspend fun seek(position: Long) {
            (from ?: upstream.also { from = it }).seek(position)
        }
    }
}
