package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.time.TimeSource

/**
 * Lets a live stream go on when its encoder starts its playlist again from a lower number (#1890).
 *
 * FFmpeg waits for a segment with a number higher than the last one, which such a playlist reaches after
 * hours or never. So the numbers of the new list go on after those of the old one here, behind a
 * discontinuity, and it is played from a few segments before its end. Everything after this reader sees
 * one stream whose numbers only rise.
 *
 * Every playlist of a stream starts again by the same step where it can, because the variants of a stream
 * are matched by their numbers. A low-latency playlist is left as it is: its requests name its numbers.
 */
internal class HlsContinuity(
    private val elapsedMicros: () -> Long = TimeSource.Monotonic.markNow().let { began -> { began.elapsedNow().inWholeMicroseconds } },
) {
    /** Told the address of the playlist that a restart was found in, once for each restart. */
    var onRestart: (String) -> Unit = {}

    /** How the numbers of a list that started again are moved: its segments from [joinRaw] on play. */
    private class Shift(val joinRaw: Long, val sequence: Long, val discontinuity: Long, val lastRawBefore: Long)

    /** What was last served of one playlist. */
    private class Served(var shift: Shift?) {
        var lastRaw = -1L
        var last = -1L
        var lastDiscontinuity = 0L
        var text = ""

        /** The addresses by number, as the server gave them. */
        val known = LinkedHashMap<Long, String>()

        /** Since when the server gives a list that is older than the one before, or null. */
        var olderSince: Long? = null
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
            val state = before ?: Served(lastShift?.takeIf { lastRaw <= it.lastRawBefore }).also { served[address] = it }
            if (before != null && lastRaw < state.lastRaw) {
                if (!isRestart(list, state)) return state.text
                val common = lastShift?.takeIf { it !== state.shift && lastRaw + it.sequence > state.last }
                state.shift = common ?: restart(list, state).also {
                    lastShift = it
                    restarted = true
                }
                state.known.clear()
                state.lastRaw = -1L
            }
            if (lastRaw > state.lastRaw || before == null) state.olderSince = null
            val shift = state.shift
            state.text = if (shift == null) text else list.written(shift.joinRaw, shift.sequence, shift.discontinuity)
            state.lastRaw = lastRaw
            state.last = lastRaw + (shift?.sequence ?: 0L)
            state.lastDiscontinuity = list.segments.last().discontinuity + (shift?.discontinuity ?: 0L)
            for (segment in list.segments) state.known[segment.sequence] = segment.address
            while (state.known.size > KNOWN_SEGMENTS) state.known.remove(state.known.keys.first())
            state.text
        }
        if (restarted) onRestart(address)
        return out
    }

    /**
     * Whether [list], whose numbers lie behind, is a new start. A delivery network can give an old list
     * for one reload, which names only segments that were there. One that stays behind is none of those.
     */
    private fun isRestart(list: RawPlaylist, state: Served): Boolean {
        if (list.segments.any { state.known[it.sequence] != it.address }) return true
        val now = elapsedMicros()
        val since = state.olderSince ?: now.also { state.olderSince = it }
        return now - since >= list.targetMicros
    }

    private fun restart(list: RawPlaylist, state: Served): Shift {
        val segments = list.segments
        // A byte range with no offset goes on from the one before it, so none is left out then.
        val from = if (segments.any { it.leansOnTheOneBefore }) 0 else maxOf(0, segments.size - SEGMENTS_BEHIND)
        val join = segments[from]
        return Shift(join.sequence, state.last + 1 - join.sequence, state.lastDiscontinuity + 1 - join.discontinuity, state.lastRaw)
    }

    private companion object {
        /** How many segments before its end the new list is played from, as FFmpeg does at a start. */
        const val SEGMENTS_BEHIND = 3
        const val KNOWN_SEGMENTS = 256
    }
}

/** A live media playlist by its segments, as the server wrote it. */
private class RawPlaylist(private val head: List<String>, val segments: List<Segment>, private val tail: List<String>, val targetMicros: Long) {

    class Segment(
        val sequence: Long,
        /** The number of its discontinuity, counted from the playlist's own first one. */
        val discontinuity: Long,
        val startsDiscontinuity: Boolean,
        val keys: List<String>,
        val map: String?,
        /** Its other lines, its address the last. */
        val lines: List<String>,
        val address: String,
    ) {
        val leansOnTheOneBefore: Boolean get() = lines.any { it.startsWith("#EXT-X-BYTERANGE:") && '@' !in it }
    }

    /** The list from the segment [joinRaw] on, with [shift] and [discontinuityShift] added to its numbers. */
    fun written(joinRaw: Long, shift: Long, discontinuityShift: Long): String = buildString {
        head.forEach { appendLine(it) }
        val kept = segments.filter { it.sequence >= joinRaw }
        val first = kept.firstOrNull() ?: segments.last()
        fun parts(segment: Segment) = segment.startsDiscontinuity || segment.sequence == joinRaw
        appendLine("#EXT-X-MEDIA-SEQUENCE:${first.sequence + shift}")
        appendLine("#EXT-X-DISCONTINUITY-SEQUENCE:${first.discontinuity + discontinuityShift - if (parts(first)) 1 else 0}")
        var keys: List<String>? = null
        var map: String? = null
        for (segment in kept) {
            if (parts(segment)) appendLine("#EXT-X-DISCONTINUITY")
            // The number of a segment is its IV when its key line names none, and its number changed.
            val stated = segment.keys.map { if (needsIv(it)) "$it,IV=0x${segment.sequence.toString(16).padStart(32, '0')}" else it }
            if (stated != keys) stated.forEach { appendLine(it) }
            keys = stated
            if (segment.map != null && segment.map != map) appendLine(segment.map)
            map = segment.map
            segment.lines.forEach { appendLine(it) }
        }
        tail.forEach { appendLine(it) }
    }

    private fun needsIv(key: String) = "METHOD=AES-128" in key && ",IV=" !in key

    companion object {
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
            var lines = ArrayList<String>()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                when {
                    line.isEmpty() -> Unit
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> discontinuity = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    line == "#EXT-X-DISCONTINUITY" -> starts = true
                    line.startsWith("#EXT-X-KEY:") -> newKeys += line
                    line.startsWith("#EXT-X-MAP:") -> map = line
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
                        segments += Segment(sequence++, discontinuity, starts, keys, map, lines, line)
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
