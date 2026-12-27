package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.ThumbnailSet
import io.github.yuroyami.kiteplayer.spi.PlayerThumbnails
import io.github.yuroyami.kiteplayer.spi.thumbnailMimeType
import kotlin.time.Duration.Companion.microseconds

/**
 * A part of a file (#1712). [wanted] says how many bytes from [from] on it has, given the ones read so far and
 * their number, or null for all that is there. [bytes] are its places in the file when they are known before a read.
 */
internal class FilePart(val from: Long, val bytes: LongRange? = null, val wanted: (ByteArray, Int) -> Int?) {
    constructor(from: Long, length: Int) : this(from, from until from + length, { _, _ -> length })
}

/**
 * The index of a BIF file, the Base Index Frames of Roku and Plex (#1712): where each picture is in the file, and
 * from when it stands.
 */
internal class BifIndex(val startsUs: LongArray, val offsets: LongArray, val lengths: IntArray, val lastEndUs: Long)

private const val BIF_HEADER = 64
private const val BIF_ENTRY = 8

/** A day of pictures, one for each second, is 86,400. */
private const val MAX_BIF_PICTURES = 200_000

/** The magic number of the format, 0x89 `BIF` CR LF 0x1A LF. */
private val BIF_MAGIC = intArrayOf(0x89, 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A)

internal fun isBif(bytes: ByteArray, length: Int = bytes.size): Boolean =
    length >= BIF_MAGIC.size && BIF_MAGIC.indices.all { bytes[it].toInt() and 0xFF == BIF_MAGIC[it] }

private fun ByteArray.uint(at: Int): Long =
    (0..3).fold(0L) { value, byte -> value or ((this[at + byte].toLong() and 0xFF) shl (8 * byte)) }

/** The start of a thumbnail file: the header and the index of a BIF file, or the whole of any other. */
internal val ThumbnailFileStart = FilePart(0) { bytes, length ->
    when {
        length < BIF_HEADER && (length < BIF_MAGIC.size || isBif(bytes, length)) -> BIF_HEADER
        !isBif(bytes, length) -> null
        else -> BIF_HEADER + BIF_ENTRY * (bytes.uint(12).coerceAtMost(MAX_BIF_PICTURES.toLong()).toInt() + 1)
    }
}

/**
 * The index in [bytes], or null when it is damaged: cut short, with no picture or more than any film has, or with
 * times or places that do not go forward.
 */
internal fun parseBif(bytes: ByteArray): BifIndex? {
    if (bytes.size < BIF_HEADER || !isBif(bytes)) return null
    val count = bytes.uint(12)
    if (count !in 1..MAX_BIF_PICTURES) return null
    val pictures = count.toInt()
    val first = BIF_HEADER + BIF_ENTRY * (pictures + 1)
    if (bytes.size < first) return null
    // Zero stands for a second.
    val unitUs = (bytes.uint(16).takeIf { it > 0 } ?: 1000L) * 1000L
    val starts = LongArray(pictures)
    val offsets = LongArray(pictures)
    val lengths = IntArray(pictures)
    for (index in 0 until pictures) {
        val at = BIF_HEADER + BIF_ENTRY * index
        // At most 2^32 times 2^32 thousandths, which a Long of microseconds does not hold.
        val time = bytes.uint(at)
        if (time > MAX_BIF_TIME_US / unitUs) return null
        starts[index] = time * unitUs
        offsets[index] = bytes.uint(at + 4)
        val length = bytes.uint(at + BIF_ENTRY + 4) - offsets[index]
        if (offsets[index] < first || length <= 0 || length > CoverFileLimit.bytes) return null
        if (index > 0 && starts[index] <= starts[index - 1]) return null
        lengths[index] = length.toInt()
    }
    val lastFor = if (pictures > 1) starts[pictures - 1] - starts[pictures - 2] else unitUs
    return BifIndex(starts, offsets, lengths, starts[pictures - 1] + lastFor)
}

/** Ten years, far past any film. */
private const val MAX_BIF_TIME_US = 315_360_000_000_000L

/**
 * The seek bar pictures of a BIF file (#1712). [fetch] reads the bytes of one picture, from an offset and of a
 * length, when a position on it is asked for. The newest are kept, up to [KEPT_BYTES].
 */
@OptIn(KitePlayerInternalApi::class)
internal class BifThumbnails(private val index: BifIndex, private val fetch: suspend (Long, Int) -> ByteArray?) : PlayerThumbnails {

    override val set: ThumbnailSet = ThumbnailSet(
        interval = index.startsUs.asList().zipWithNext { a, b -> b - a }.distinct().singleOrNull()?.microseconds,
    )

    /** Each picture is a request of its own. */
    override val newestOnly: Boolean get() = true

    // The player asks for one picture at a time.
    private val kept = LinkedHashMap<Int, ByteArray>()
    private var keptBytes = 0

    override suspend fun at(position: Pts): StreamThumbnail? {
        val atUs = position.micros
        val found = index.startsUs.asList().binarySearch(atUs)
        val at = if (found >= 0) found else -found - 2
        if (at < 0) return null
        val bytes = kept.remove(at)?.also { keptBytes -= it.size }
            ?: fetch(index.offsets[at], index.lengths[at])?.takeIf { it.size == index.lengths[at] } ?: return null
        kept[at] = bytes
        keptBytes += bytes.size
        while (keptBytes > KEPT_BYTES && kept.size > 1) kept.remove(kept.keys.first())?.let { keptBytes -= it.size }
        return StreamThumbnail(
            image = bytes,
            mimeType = thumbnailMimeType("", bytes),
            x = 0,
            y = 0,
            width = 0,
            height = 0,
            start = index.startsUs[at].microseconds,
            // Nothing follows the last one, so it stands for the rest.
            end = (index.startsUs.getOrNull(at + 1) ?: maxOf(index.lastEndUs, atUs + 1)).microseconds,
        )
    }

    private companion object {
        const val KEPT_BYTES = 4 * 1024 * 1024
    }
}
