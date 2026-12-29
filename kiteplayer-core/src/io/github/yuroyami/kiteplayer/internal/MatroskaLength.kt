package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Pts

/**
 * How long the Matroska or WebM file behind this reader is, from the times in its last clusters (#1826), or null when they do
 * not tell. A file that a browser records or that went through a pipe states no length, and it has no index to seek by.
 */
internal suspend fun MediaIo.matroskaLength(): Pts? {
    val size = size ?: return null
    if (!seekable) return null
    val head = part(0, minOf(size, MATROSKA_PARTS[0]).toInt()) ?: return null
    val tickNanos = clusterTicks(head)
    val first = firstBlock(head) ?: return null
    for (length in MATROSKA_PARTS) {
        val from = maxOf(0L, size - length)
        val tail = part(from, (size - from).toInt()) ?: return null
        lastEnd(tail)?.let { end ->
            val ticks = end - first
            if (ticks <= 0 || ticks > Long.MAX_VALUE / tickNanos) return null
            return Pts(ticks * tickNanos / 1_000)
        }
        if (from == 0L) return null
    }
    return null
}

/** How much of the end is read, one after the other: a cluster of a browser can hold ten seconds. */
private val MATROSKA_PARTS = longArrayOf(1L shl 20, 4L shl 20, 16L shl 20)

/** [length] bytes from [from], or null when they do not all come. */
private suspend fun MediaIo.part(from: Long, length: Int): ByteArray? {
    seek(from)
    val part = ByteArray(length)
    var filled = 0
    var empty = 0
    while (filled < length) {
        val count = read(part, filled, length - filled)
        if (count < 0) return null
        if (count == 0) {
            if (++empty > MOST_EMPTY_READS) return null
            kotlinx.coroutines.delay(EMPTY_READ_PAUSE_MS)
        } else {
            empty = 0
        }
        filled += count
    }
    return part
}

private const val MOST_EMPTY_READS = 200
private const val EMPTY_READ_PAUSE_MS = 10L

private const val ID_CLUSTER = 0x1F43B675L
private const val ID_TIMESTAMP = 0xE7L
private const val ID_SIMPLE_BLOCK = 0xA3L
private const val ID_BLOCK_GROUP = 0xA0L
private const val ID_BLOCK = 0xA1L
private const val ID_BLOCK_DURATION = 0x9BL
private const val UNKNOWN = -1L

/** An element of the file: its [id], and its content from [start] of [length] bytes, or [UNKNOWN]. */
private class Element(val id: Long, val start: Int, val length: Long) {
    val end: Long get() = start + length
}

private fun elementAt(bytes: ByteArray, at: Int): Element? {
    if (at >= bytes.size) return null
    val idBytes = (bytes[at].toInt() and 0xFF).countLeadingZeroBits() - 24 + 1
    if (idBytes > 4 || at + idBytes >= bytes.size) return null
    val id = numberAt(bytes, at, idBytes)
    val sizeAt = at + idBytes
    val first = bytes[sizeAt].toInt() and 0xFF
    val sizeBytes = first.countLeadingZeroBits() - 24 + 1
    if (sizeBytes > 8 || sizeAt + sizeBytes > bytes.size) return null
    val mask = (1L shl (7 * sizeBytes)) - 1
    val length = numberAt(bytes, sizeAt, sizeBytes) and mask
    return Element(id, sizeAt + sizeBytes, if (length == mask) UNKNOWN else length)
}

private fun numberAt(bytes: ByteArray, at: Int, count: Int): Long {
    var value = 0L
    for (index in at until at + count) value = (value shl 8) or (bytes[index].toLong() and 0xFF)
    return value
}

/** How long one step of the times of the file is, in nanoseconds: 1 ms unless the file says another. */
private fun clusterTicks(head: ByteArray): Long {
    // TimestampScale, before the first cluster.
    for (at in 0 until head.size - 4) {
        if (numberAt(head, at, 4) == ID_CLUSTER) break
        if (numberAt(head, at, 3) != 0x2AD7B1L) continue
        val element = elementAt(head, at) ?: continue
        if (element.length in 1..8 && element.end <= head.size) return numberAt(head, element.start, element.length.toInt()).takeIf { it > 0 } ?: 1_000_000
    }
    return 1_000_000
}

/** The timestamp of the cluster at [at], with the element that holds it, or null when no cluster is there. */
private fun clusterTime(bytes: ByteArray, at: Int): Pair<Element, Long>? {
    val cluster = elementAt(bytes, at)?.takeIf { it.id == ID_CLUSTER } ?: return null
    var place = cluster.start
    // A checksum or a filler can stand before it.
    repeat(3) {
        val inner = elementAt(bytes, place) ?: return null
        if (inner.length < 0 || inner.end > bytes.size) return null
        if (inner.id == ID_TIMESTAMP) return if (inner.length in 0..8) inner to numberAt(bytes, inner.start, inner.length.toInt()) else null
        if (inner.id != 0xBFL && inner.id != 0xECL) return null
        place = inner.end.toInt()
    }
    return null
}

private fun nextCluster(bytes: ByteArray, from: Int): Int {
    for (at in from until bytes.size - 4) if (numberAt(bytes, at, 4) == ID_CLUSTER && clusterTime(bytes, at) != null) return at
    return -1
}

/** The time of the first block of the file, in steps. */
private fun firstBlock(head: ByteArray): Long? {
    val at = nextCluster(head, 0).takeIf { it >= 0 } ?: return null
    var first: Long? = null
    eachBlock(head, at) { _, time, _ ->
        first = minOf(first ?: time, time)
    }
    return first
}

/** Where the last block of [tail] ends, in steps, or null without a whole cluster head in it. */
private fun lastEnd(tail: ByteArray): Long? {
    val at = nextCluster(tail, 0).takeIf { it >= 0 } ?: return null
    val last = HashMap<Long, Long>()
    var end: Long? = null
    eachBlock(tail, at) { track, time, stated ->
        val before = last[track]
        // Without a stated length the last block lasts as long as the one before it.
        val length = stated ?: before?.let { (time - it).takeIf { gap -> gap in 0..MOST_STEPS } } ?: 0L
        last[track] = maxOf(before ?: time, time)
        end = maxOf(end ?: time, time + length)
    }
    return end
}

private const val MOST_STEPS = 1_000L

/** Tells the track, the time and the stated length of each block from the cluster at [from] on, for as long as they can be read. */
private fun eachBlock(bytes: ByteArray, from: Int, block: (track: Long, time: Long, length: Long?) -> Unit) {
    var (at, time) = clusterTime(bytes, from)?.let { it.first.end.toInt() to it.second } ?: return
    while (true) {
        val element = elementAt(bytes, at) ?: return
        when (element.id) {
            ID_CLUSTER -> {
                val next = clusterTime(bytes, at) ?: return
                at = next.first.end.toInt()
                time = next.second
                continue
            }
            ID_SIMPLE_BLOCK -> blockHead(bytes, element.start)?.let { (track, offset) -> block(track, time + offset, null) }
            ID_BLOCK_GROUP -> {
                var inner = element.start
                var found: Pair<Long, Int>? = null
                var length: Long? = null
                while (inner < element.end) {
                    val part = elementAt(bytes, inner) ?: break
                    if (part.id == ID_BLOCK) found = blockHead(bytes, part.start)
                    if (part.id == ID_BLOCK_DURATION && part.length in 1..8 && part.end <= bytes.size) length = numberAt(bytes, part.start, part.length.toInt())
                    if (part.length < 0 || part.end > bytes.size) break
                    inner = part.end.toInt()
                }
                found?.let { (track, offset) -> block(track, time + offset, length) }
            }
        }
        if (element.length < 0 || element.end > bytes.size) return
        at = element.end.toInt()
    }
}

/** The track of the block at [at], and its time after the one of its cluster. */
private fun blockHead(bytes: ByteArray, at: Int): Pair<Long, Int>? {
    if (at >= bytes.size) return null
    val trackBytes = (bytes[at].toInt() and 0xFF).countLeadingZeroBits() - 24 + 1
    if (trackBytes > 8 || at + trackBytes + 2 > bytes.size) return null
    return numberAt(bytes, at, trackBytes) to numberAt(bytes, at + trackBytes, 2).toShort().toInt()
}
