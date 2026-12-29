@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.FFmpegError
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.FieldOrder
import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.Packet
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PictureCrop
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/**
 * One preview image: a complete file in [format], [width] by [height] pixels, taken at
 * [position]. Two thumbnails are equal when every field is, the contents of [bytes] included.
 */
public class Thumbnail(
    public val position: Duration,
    public val width: Int,
    public val height: Int,
    public val bytes: ByteArray,
    public val format: SnapshotFormat,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Thumbnail && position == other.position && width == other.width &&
            height == other.height && format == other.format && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + bytes.contentHashCode()
        return 31 * result + format.hashCode()
    }

    override fun toString(): String =
        "Thumbnail(position=$position, width=$width, height=$height, " +
            "bytes=${bytes.contentToString()}, format=$format)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        width: Int = this.width,
        height: Int = this.height,
        bytes: ByteArray = this.bytes,
        format: SnapshotFormat = this.format,
    ): Thumbnail = Thumbnail(
        position = position,
        width = width,
        height = height,
        bytes = bytes,
        format = format,
    )
}

/** Seek previews and library grids: images at positions, scaled and encoded in one call. */
public object Thumbnails {

    /**
     * One image per position, shown as a renderer shows the picture and scaled to at most
     * [maxWidth] wide with the aspect kept, encoded in [format]. The container's crop, the sample
     * aspect and the display matrix's mirror and turn all apply first (#608), so a portrait phone
     * recording gives a portrait image and an anamorphic picture keeps its proportions; each
     * [Thumbnail] reports the size its image has. Opens the item once, or once for each stream run
     * that holds a position (#706), and closes each open before returning. Each image is the frame shown at its position, decoded forward from the keyframe
     * before it, and the last frame for a position at or past the end of the picture. A hardware-decoded frame is downloaded first; the
     * filters run on a graph built for the first frame's geometry and built again when a frame's
     * geometry differs. The work runs off the caller's thread, and a cancel takes effect between
     * two positions. On the web the browser draws and encodes the images, on wasmJs in a browser or
     * a worker (#1235).
     *
     * With [exact] false each image is the keyframe at or before its position (#1274), and its
     * [Thumbnail.position] says where that is. One keyframe decodes in a tenth of the time, which
     * suits a grid of pictures or a film with keyframes close together.
     *
     * @throws IllegalArgumentException for an item with no video stream, or a [maxWidth] below one
     * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the open, a seek or a decode fails
     * @throws io.github.yuroyami.kiteplayer.PlaybackException when the item's own reader fails during the open
     */
    @Throws(Exception::class)
    public suspend fun at(
        item: MediaItem,
        positions: List<Duration>,
        maxWidth: Int = 320,
        format: SnapshotFormat = SnapshotFormat.Jpeg,
        exact: Boolean = true,
    ): List<Thumbnail> = withContext(blockingWork) {
        require(maxWidth > 0) { "maxWidth must be positive, was $maxWidth" }
        val taken = arrayOfNulls<Thumbnail>(positions.size)
        // Each position goes to the stream run that holds it, at its time in that run's open (#706).
        suspend fun take(stuck: Boolean) = eachRun(item, wanted = { place -> positions.any { place.holds(it.inWholeMicroseconds) } }) { place, source ->
            val mine = positions.indices.filter { taken[it] == null && place.holds(positions[it].inWholeMicroseconds) }
            if (mine.isEmpty()) return@eachRun
            val stream = source.primaryVideo
                ?: throw IllegalArgumentException("${item.label} has no video stream to take a thumbnail from")
            val frameRate = stream.video?.frameRate ?: Rational(25, 1)
            val shown = stream.shownAs(maxWidth)
            val writer = browserImages?.writer(format) ?: FFmpegImageWriter(format, frameRate)
            val pictures = ShownPictures(source, stream, stuck, tellsStuck = !stuck)
            try {
                var last: Thumbnail? = null
                var lastKeyframeUs: Long? = null
                // Rising, so one decoder decodes on from place to place (#1202).
                for (slot in mine.sortedBy { positions[it] }) taken[slot] = run take@{
                    val position = positions[slot]
                    ensureActive()
                    if (!exact) {
                        // Two places near each other often have one keyframe, which is taken once (#1871).
                        val keyframe = pictures.keyframeAt(position.inWholeMicroseconds - place.atUs) { at ->
                            lastKeyframeUs?.takeIf { abs(it - at) <= 1 }
                        }
                            ?: throw IllegalArgumentException("the video stream has no picture to take a thumbnail from")
                        val picture = keyframe.picture ?: return@take checkNotNull(last)
                        lastKeyframeUs = keyframe.startUs
                        val image = writer.write(picture, shown)
                        val at = keyframe.startUs?.let { (it + place.atUs).microseconds } ?: position
                        return@take Thumbnail(at, image.width, image.height, image.bytes, format)
                    }
                    val decoded = pictures.at(position.inWholeMicroseconds - place.atUs)
                        ?: return@take checkNotNull(last).copy(position = position)
                    val software = if (decoded.info.isHardware) decoded.use { it.downloadFromHardware() } else decoded
                    val image = writer.write(software, shown)
                    Thumbnail(position, image.width, image.height, image.bytes, format)
                }.also { last = it }
            } finally {
                pictures.close()
                writer.close()
            }
        }
        try {
            take(stuck = false)
        } catch (_: FileCannotSeek) {
            // The refused seek can have moved the file, so it is read from its start in a new open.
            taken.fill(null)
            take(stuck = true)
        }
        taken.map { checkNotNull(it) }
    }

    /** [at] from before its `exact`, kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    @Throws(Exception::class)
    public suspend fun at(
        item: MediaItem,
        positions: List<Duration>,
        maxWidth: Int = 320,
        format: SnapshotFormat = SnapshotFormat.Jpeg,
    ): List<Thumbnail> = at(item, positions, maxWidth, format, exact = true)
}

/** A file refused its first seek. */
private class FileCannotSeek : Exception()

/** FFmpeg's names of the raw streams that hold no times to seek by. */
private val RAW_STREAMS = setOf("h264", "hevc", "vvc", "evc", "vc1", "cavsvideo", "avs2", "avs3", "dirac")

/** How a renderer shows this stream's pictures, at most [maxWidth] wide. */
internal fun StreamInfo.shownAs(maxWidth: Int): ShownAs = ShownAs(
    crop = video?.crop?.let { PictureCrop(top = it.top, bottom = it.bottom, left = it.left, right = it.right) },
    rotationDegrees = rotationDegrees,
    mirrored = mirrored,
    maxWidth = maxWidth,
)

/**
 * A keyframe, which the caller closes, and where it is shown in the film, when it says. No [picture]
 * means one that the caller has already, at [startUs].
 */
internal class Keyframe(val picture: Frame?, val startUs: Long?)

/**
 * The pictures of [stream] that are on screen at places of its film, through one decoder (#1202).
 * Asked in rising order it decodes on to a place less than two seconds ahead, and seeks for any other.
 */
internal class ShownPictures(
    private val source: MediaSource,
    private val stream: StreamInfo,
    stuck: Boolean = false,
    /** Whether [FileCannotSeek] tells that the file turned out not to seek. */
    private val tellsStuck: Boolean = false,
) : AutoCloseable {
    private val decoder = source.openDecoder(stream)
    private val reader = try {
        source.openPacketReader(listOf(stream))
    } catch (failure: Throwable) {
        decoder.close()
        throw failure
    }

    /** Where the picture given out last starts. */
    private var givenUs: Long? = null

    /** Whether a picture was given out since the last move, which one of a raw stream need not say with a time. */
    private var given = false

    /** The first picture after the last place asked for, decoded and not given out. */
    private var next: Frame? = null
    private var nextUs: Long? = null
    private var heldPacket: Packet? = null
    private var draining = false
    private var fresh = true

    /**
     * Whether the file cannot seek (#1898). The one packet of a cover and what was read of a raw stream
     * are lost in a seek that FFmpeg refuses, so those are not asked. Any other file shows it by refusing.
     */
    private var stuck = stuck || stream.disposition.attachedPicture || source.formatName in RAW_STREAMS

    /** How many pictures were decoded one after the other from the start, or a negative number after a move. */
    private var decoded = 0L

    /** The length of an HLS film, whose times need care where its clock starts again, or null for all else. */
    private val hlsLength: Long? = source.durationMicros.takeIf { source.formatName == "hls" }

    /** Where to seek for [micros]: earlier where the clock of the film starts again. */
    private fun aimFor(micros: Long): Long = hlsLength?.let { beforeClockRound(micros, source.startTimeMicros, it, segment = null) } ?: micros

    private fun onTimeline(micros: Long): Long =
        (if (hlsLength != null) onOneClock(micros, source.startTimeMicros) else micros) - source.startTimeMicros

    /**
     * The picture on screen at [micros] (#1158): the last one that starts at or before it, so the
     * last picture of the stream for a place at or past its end, and the first one for a place
     * before that. Null when it is the one given out last. The caller closes it.
     */
    suspend fun at(micros: Long): Frame? {
        val last = givenUs
        if (last != null && micros >= last) {
            val ahead = if (next == null) null else nextUs
            if (ahead != null && micros < ahead) return null
            if (stuck || micros - last < DECODE_ON_US || (draining && decoder.isDrained)) return walkTo(micros)
        }
        // A decode can start a little after the place it was asked for, so with no picture that
        // early it starts again from further back.
        for (back in longArrayOf(0L, 1_000_000L, 10_000_000L, Long.MAX_VALUE)) {
            val from = if (back >= micros) 0L else micros - back
            val moved = moveTo(from)
            walkTo(micros)?.let { return it }
            if (!moved && given) return null
            if (!moved || from == 0L) break
        }
        val first = next ?: throw IllegalArgumentException("the video stream has no picture to take a thumbnail from")
        next = null
        givenUs = nextUs
        given = true
        return first
    }

    /**
     * The keyframe at or before [micros] (#1274), or the first one for a place before it. Null when
     * the stream has none.
     *
     * [had] answers the start of a picture the caller has already for the place a keyframe is at, or
     * null. Such a keyframe is not decoded: a 4K one takes about 40 ms, and a finger on the seek bar
     * asks for the same one at each step (#1871).
     */
    suspend fun keyframeAt(micros: Long, had: (Long) -> Long? = { null }): Keyframe? {
        // Near that place the seek lands on an earlier keyframe, so the film is decoded on from it.
        if (aimFor(micros) != micros) return Keyframe(at(micros), givenUs)
        // A container with no index can land past the place it was asked for.
        for (back in longArrayOf(0L, 2_000_000L, 20_000_000L, Long.MAX_VALUE)) {
            val from = if (back >= micros) 0L else micros - back
            // A file that cannot seek is read up to the place, so its picture there costs no more.
            // Asked for the start too, because the keyframe is decoded alone and leaves the decoder at its end.
            if (!moveTo(from, always = true)) return Keyframe(at(micros), givenUs)
            var known: Long? = null
            val frame = keyframeAhead { start -> had(start)?.also { known = it } != null }
            known?.let { if (from == 0L || it <= micros) return Keyframe(null, it) else continue }
            val picture = frame ?: run {
                // One packet was not a whole picture, so the decoder gets what follows too.
                val _ = moveTo(from)
                decode()
            }
            if (picture != null) {
                val at = startOf(picture)
                if (from == 0L || at == null || at <= micros) return Keyframe(picture, at)
                picture.close()
            }
            if (from == 0L) break
        }
        return null
    }

    /**
     * The next keyframe, decoded alone, or null when it does not decode alone, there is none, or
     * [skip] says so of its place.
     */
    private suspend fun keyframeAhead(skip: (Long) -> Boolean): Frame? {
        // The two fields of an interlaced picture can be two packets.
        val order = stream.video?.fieldOrder
        if (order == FieldOrder.TopFirst || order == FieldOrder.BottomFirst) return null
        fresh = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val packet = reader.read() ?: return null
            packet.use {
                if (!it.isKeyframe) return@use
                if (it.ptsMicros?.let { at -> skip(onTimeline(at)) } == true) return null
                if (decoder.send(it)) return drained()
            }
        }
    }

    private fun drained(): Frame? {
        draining = true
        while (!decoder.isDrained) {
            decoder.receive()?.let { return it }
            val _ = decoder.send(null)
        }
        return null
    }

    /** Moves to [from], or answers false for a file that cannot seek, which then stays where it is (#1898). */
    private fun moveTo(from: Long, always: Boolean = false): Boolean {
        if (fresh && from == 0L && !always) return true
        if (stuck) return false
        try {
            reader.seek(aimFor(from))
        } catch (failure: FFmpegException) {
            if (failure.error !is FFmpegError.SeekRefused) throw failure
            stuck = true
            if (tellsStuck) throw FileCannotSeek()
            return false
        }
        next?.close()
        next = null
        heldPacket?.close()
        heldPacket = null
        givenUs = null
        given = false
        decoder.flush()
        draining = false
        decoded = if (from == 0L) 0L else Long.MIN_VALUE
        return true
    }

    /** Decodes on past [micros], keeping the picture after it. Null when no picture came before that one. */
    private suspend fun walkTo(micros: Long): Frame? {
        var shown: Frame? = null
        var shownUs: Long? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val held = next
                val frame = held ?: decode() ?: break
                next = null
                val at = if (held != null) nextUs else startOf(frame) ?: countedUs()
                if (at != null && at > micros) {
                    next = frame
                    nextUs = at
                    break
                }
                shown?.close()
                shown = frame
                shownUs = at
            }
        } catch (failure: Throwable) {
            shown?.close()
            throw failure
        }
        if (shown != null) {
            givenUs = shownUs
            given = true
        }
        return shown
    }

    /** The next picture in the order they are shown, or null at the end. */
    private fun decode(): Frame? {
        fresh = false
        while (true) {
            decoder.receive()?.let {
                decoded++
                return it
            }
            if (decoder.isDrained) return null
            if (draining) {
                val _ = decoder.send(null)
                continue
            }
            val packet = heldPacket ?: reader.read()
            heldPacket = packet
            if (packet == null) {
                draining = true
            } else if (decoder.send(packet)) {
                heldPacket = null
                packet.close()
            }
        }
    }

    /** Where the picture decoded last starts by the count of them, for a raw stream, which holds no times (#1898). */
    private fun countedUs(): Long? {
        val rate = stream.video?.frameRate?.takeIf { it.num > 0 && it.den > 0 } ?: return null
        return if (decoded <= 0L) null else (decoded - 1) * 1_000_000L * rate.den / rate.num
    }

    private fun startOf(frame: Frame): Long? {
        val info = frame.info
        return if (info.hasPts) onTimeline((info.ptsSeconds * 1_000_000).roundToLong()) else null
    }

    override fun close() {
        next?.close()
        heldPacket?.close()
        reader.close()
        decoder.close()
    }

    private companion object {
        /** How far ahead decoding on costs less than a seek, as KiteFFmpeg's extractor has it. */
        const val DECODE_ON_US = 2_000_000L
    }
}
