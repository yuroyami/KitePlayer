@file:OptIn(io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.MediaByteSource
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.spi.SubtitleFileReading
import io.github.yuroyami.kiteplayer.subtitle.AssParser
import io.github.yuroyami.kiteplayer.subtitle.BitmapRegion
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * External subtitle files in the formats the Kotlin readers do not know, read by FFmpeg's own
 * subtitle demuxers and decoders (#492): SAMI, MicroDVD, SubViewer and SBV, MPL2, JACOsub, VPlayer,
 * PJS, RealText, Spruce STL, Scenarist SCC, and the image tracks of VobSub and Blu-ray `.sup` files.
 *
 * A text format is handed to FFmpeg as the engine read it, in UTF-8, so the encoding the engine
 * decided holds, as mpv's `sub-codepage` does. An image format is handed to FFmpeg as its bytes. A
 * VobSub index on disk is opened by its path, because FFmpeg reads the pictures from the `.sub` file
 * beside it, and any other is handed over together with that file (#1269). The times stay the file's own: a subtitle file's first line is not its origin.
 */
internal object SubtitleFiles {

    /**
     * Runs on the blocking-work dispatcher, as every analysis call does (#923): FFmpeg blocks
     * here, and on Dispatchers.Default a long read held a thread of the pool that converts frames
     * and schedules desktop video.
     */
    suspend fun read(
        bytes: ByteArray,
        text: String,
        uri: String,
        readBeside: suspend (uri: String) -> ByteArray?,
    ): SubtitleFileReading? =
        withContext(blockingWork) {
            try {
                vobSub(bytes, text, uri, readBeside) ?: readNow(bytes, text, uri)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // FFmpeg has no reader for it, or the bytes are not what their name says. An Error,
                // such as a memory that ran out, goes to the engine, which names it (#1094).
                null
            }
        }

    /**
     * The pictures of a VobSub pair (#1269), or null when the file is no part of one or the other half
     * cannot be read. A pair on disk is opened by its path. Anywhere else both halves are read whole
     * first, through the reader of the item, so nothing waits for the network inside FFmpeg.
     */
    private suspend fun vobSub(
        bytes: ByteArray,
        text: String,
        uri: String,
        readBeside: suspend (uri: String) -> ByteArray?,
    ): SubtitleFileReading? {
        val given = when {
            text.startsWith(VOBSUB_INDEX) -> true
            startsLikeMpegProgram(bytes) -> false
            else -> return null
        }
        val (from, to) = if (given) ".idx" to ".sub" else ".sub" to ".idx"
        val path = localPath(uri)
        if (path != null && path.endsWith(from, ignoreCase = true)) {
            // An index at a path that holds nothing can still be one that the item's reader knows.
            attempt { open(MediaSource.open(if (given) path else path.dropLast(from.length) + to), text) }?.let { return it }
        }
        val other = besideAddress(uri, from, to)?.let { readBeside(it) } ?: return null
        val index = if (given) bytes else other
        val pictures = if (given) other else bytes
        if (!startsLikeMpegProgram(pictures)) return null
        // The name is ours, so FFmpeg asks for one file only and every address it can ask for is that one.
        return open(MediaSource.open(BytesSource(index), url = "film.idx", nestedOpener = { BytesSource(pictures) }), text)
    }

    /** [uri] with the ending [to] for [from], and its query as it is, or null when it ends in another way. */
    private fun besideAddress(uri: String, from: String, to: String): String? {
        val end = if ("://" in uri) uri.indexOfAny(charArrayOf('?', '#')).takeIf { it >= 0 } ?: uri.length else uri.length
        val address = uri.substring(0, end)
        if (!address.endsWith(from, ignoreCase = true)) return null
        val shouts = address.takeLast(from.length - 1).all { it.isUpperCase() }
        return address.dropLast(from.length) + (if (shouts) to.uppercase() else to) + uri.substring(end)
    }

    private inline fun attempt(read: () -> SubtitleFileReading?): SubtitleFileReading? = try {
        read()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }

    private suspend fun readNow(bytes: ByteArray, text: String, uri: String): SubtitleFileReading? {
        // An image track's bytes are no text, and a text track's encoding is the engine's call. A
        // probe of the raw bytes that FFmpeg refuses is one candidate that failed, not the file: a
        // UTF-16 MicroDVD file is refused as bytes and reads as its decoded text (#492).
        val asBytes = attempt { open(MediaSource.open(BytesSource(bytes)), text, imagesOnly = true) }
        if (asBytes != null) return asBytes
        val utf8 = text.encodeToByteArray()
        return open(MediaSource.open(BytesSource(utf8)), text)
    }

    /** The cues of the first subtitle stream of [source], which this closes; null when it has none to give. */
    private suspend fun open(source: MediaSource, text: String, imagesOnly: Boolean = false): SubtitleFileReading? = source.use {
        val stream = source.streams.firstOrNull { it.type == MediaType.Subtitle } ?: return null
        val images = stream.codec.name in IMAGE_CODECS
        if (imagesOnly && !images) return null
        val cues = decodeAll(source, stream, images)
        if (cues.isEmpty()) return null
        val format = source.formatName.substringBefore(',')
        SubtitleFileReading(
            cues = cues,
            format = format,
            assumedFrameRate = if (format == "microdvd" && !namesItsRate(stream, text)) MICRODVD_DEFAULT_RATE else null,
        )
    }

    private suspend fun decodeAll(source: MediaSource, stream: StreamInfo, images: Boolean): List<SubtitleCue> {
        val track = AssParser.trackParser("")
        val cues = mutableListOf<SubtitleCue>()
        val unpacked = UnpackedPictures()
        source.openSubtitleDecoder(stream).use { decoder ->
            source.openPacketReader(listOf(stream)).use { reader ->
                while (cues.size < MAX_CUES) {
                    currentCoroutineContext().ensureActive()
                    val packet = reader.read()
                    val subtitle = try {
                        if (packet == null) decoder.drain() else decoder.decode(packet)
                    } catch (_: io.github.yuroyami.kiteffmpeg.FFmpegException) {
                        null
                    }
                    val packetStart = packet?.ptsMicros
                    val packetEnd = packet?.durationMicros?.let { duration -> packetStart?.plus(duration) }
                    packet?.close()
                    if (subtitle != null) {
                        val start = subtitle.startMicros ?: packetStart
                        if (start != null) {
                            val end = subtitle.endMicros?.takeIf { it > start }
                                ?: packetEnd?.takeIf { it > start }
                                ?: SubtitleCue.OPEN_END
                            if (images) {
                                cues += picture(subtitle, start, end, unpacked)
                            } else {
                                subtitle.texts.forEach { event -> track.parseEvent(event, start, end)?.let(cues::add) }
                            }
                        }
                    }
                    if (packet == null) break
                }
            }
        }
        return closed(cues)
    }

    private fun picture(
        subtitle: io.github.yuroyami.kiteffmpeg.Subtitle,
        start: Long,
        end: Long,
        unpacked: UnpackedPictures,
    ): SubtitleCue.Bitmap {
        val images = subtitle.images.filter { isPicture(it.width, it.height) }
        val width = subtitle.canvasWidth.takeIf { it > 0 } ?: images.maxOfOrNull { it.x + it.width } ?: 1
        val height = subtitle.canvasHeight.takeIf { it > 0 } ?: images.maxOfOrNull { it.y + it.height } ?: 1
        return SubtitleCue.Bitmap(
            startMicros = start,
            endMicros = end,
            regions = images.map { image ->
                BitmapRegion(
                    x = image.x,
                    y = image.y,
                    width = image.width,
                    height = image.height,
                    canvasWidth = width,
                    canvasHeight = height,
                    bitmap = packedBitmap(image.width, image.height, image.rgba, unpacked),
                    forced = image.forced,
                )
            },
        )
    }

    /**
     * [cues] sorted, each open end closed at the next later start, as a Blu-ray track ends a picture
     * with the next one, and the pictures that only clear the screen left out, their work done. A
     * last cue still open runs for [LAST_OPEN_CUE_MICROS].
     */
    private fun closed(cues: List<SubtitleCue>): List<SubtitleCue> {
        val sorted = cues.sortedBy { it.startMicros }.toMutableList()
        // One pass from the end, which knows the next later start of each cue.
        var later: Long? = null
        for (index in sorted.indices.reversed()) {
            val cue = sorted[index]
            sorted.getOrNull(index + 1)?.let { if (it.startMicros > cue.startMicros) later = it.startMicros }
            if (cue.endMicros == SubtitleCue.OPEN_END) sorted[index] = cue.endingAt(later ?: (cue.startMicros + LAST_OPEN_CUE_MICROS))
        }
        return sorted.filterNot { it is SubtitleCue.Bitmap && it.regions.isEmpty() }
    }

    private fun SubtitleCue.endingAt(end: Long): SubtitleCue = when (this) {
        is SubtitleCue.Text -> copy(endMicros = end)
        is SubtitleCue.Bitmap -> copy(endMicros = end)
    }

    /**
     * Whether a MicroDVD file names its frame rate (#1384). FFmpeg gives the stream a time base of one
     * frame, so any other than the one of the rate it assumes was read from the file. At that rate the
     * text decides, read as FFmpeg reads it: a line near the start on frame 0 or 1, with a number
     * first and anything behind it.
     */
    private fun namesItsRate(stream: StreamInfo, text: String): Boolean {
        val frame = stream.timeBase
        if (frame.num > 0 && frame.den > 0 && abs(frame.den.toDouble() / frame.num - MICRODVD_DEFAULT_RATE) > RATE_TOLERANCE) return true
        return text.trimStart('\uFEFF').lineSequence().filter { it.isNotBlank() }.take(RATE_LINES)
            .any { line ->
                val rate = MICRODVD_RATE_LINE.matchAt(line.trim(), 0)?.groupValues?.get(1)?.toDoubleOrNull()
                rate != null && rate > 3.0 && rate < 100.0
            }
    }

    /** An MPEG program stream's pack header, which a VobSub `.sub` file opens with. */
    private fun startsLikeMpegProgram(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte() &&
            bytes[3] == 0xBA.toByte()

    /**
     * A local file's path for [uri], a `file:` address with its escapes decoded (#655), or null for
     * an address FFmpeg must not be handed.
     */
    private fun localPath(uri: String): String? {
        val path = FileUri.localPath(uri) ?: return null
        val whole = uri.startsWith("file:", ignoreCase = true) || path.startsWith("/") ||
            path.length > 2 && path[1] == ':' && (path[2] == '\\' || path[2] == '/')
        return path.takeIf { whole }
    }

    /** A file the engine already read, handed to FFmpeg whole. */
    private class BytesSource(private val bytes: ByteArray) : MediaByteSource {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override fun seek(position: Long) {
            this.position = position.coerceIn(0L, bytes.size.toLong()).toInt()
        }

        override fun close() = Unit
    }

    /** How a VobSub index begins. */
    private const val VOBSUB_INDEX = "# VobSub index file"

    private val IMAGE_CODECS = setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

    /** The start of MicroDVD's frame-rate line, with or without its second frame number. */
    private val MICRODVD_RATE_LINE = Regex("\\{[01]\\}\\{\\d*\\}\\s*(\\d+(?:\\.\\d*)?)")

    /** How many lines at the start may hold the rate, as FFmpeg's reader looks for it. */
    private const val RATE_LINES = 3

    /** Closer rates than this are one rate, written as 23.976 or as 24000/1001. */
    private const val RATE_TOLERANCE = 0.005

    /** The rate FFmpeg's MicroDVD reader counts a file without that line at, 23.976 frames a second. */
    private const val MICRODVD_DEFAULT_RATE: Double = 24_000.0 / 1_001.0

    private const val LAST_OPEN_CUE_MICROS: Long = 5_000_000

    /** As many cues as a subtitle file of the Kotlin readers may give. */
    private const val MAX_CUES: Int = 100_000
}
