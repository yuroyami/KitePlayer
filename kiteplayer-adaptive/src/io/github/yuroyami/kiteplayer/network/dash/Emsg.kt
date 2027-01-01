@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.DashEvent
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SourceRefusal
import io.github.yuroyami.kiteplayer.TimedMetadata
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/*
 * The DASH events a media segment carries in `emsg` boxes (ISO/IEC 23009-1, 5.10.3.3), which
 * FFmpeg's MP4 reader skips (#702). A set that declares a scheme with `InbandEventStream` has its
 * segments' top-level boxes read as they pass, and each `emsg` box of a declared scheme becomes a
 * DashEvent on the plan's timeline.
 */

/** The most bytes an `emsg` box may have to be read. A message is a few hundred bytes. */
private const val MAX_EMSG_BYTES = 1 shl 20

/** The most bytes a `moof` box may have to be read for its decode time. */
private const val MAX_MOOF_BYTES = 4 shl 20

/** The most bytes of events that wait for one `moof`, or for the player. */
internal const val MAX_WAITING_EMSG_BYTES: Int = 4 shl 20

/** The value `event_duration` takes for an event of unknown length. */
private const val UNKNOWN_DURATION = 0xFFFF_FFFFL

/**
 * Reads the top-level boxes of one media segment as its bytes pass, and hands [found] each
 * `emsg` event of a scheme in [schemes] with its time on the plan's timeline. [startMicros] is
 * where the segment starts there. A version 0 box states its time from the segment's start; a
 * version 1 box states it on the track's media timeline, in the box's own timescale, and the
 * segment's first `tfdt` says where the segment starts there, in [trackTimescale] (#1302). CMAF
 * requires both to be the same (ISO/IEC 23000-19, 7.4.5), so without one the box's own counts.
 * Bytes that are not MP4 boxes stop the reading, and nothing is handed out for them.
 */
internal class EmsgScanner(
    private val schemes: Set<String>,
    private val startMicros: Long,
    private val trackTimescale: Long? = null,
    private val found: (Long, DashEvent) -> Unit,
) {
    private val header = ByteArray(16)
    private var headerFill = 0

    /** The bytes left of the box being skipped or kept. */
    private var left = 0L

    /** The box being kept, and how much of it has arrived, or null while skipping. */
    private var kept: ByteArray? = null
    private var keptFill = 0
    private var keptType = ""

    private var stopped = false

    /** The segment's first decode time, once its first `moof` was read. */
    private var decodeTime: Long? = null

    /** The version 1 boxes read before the `moof` that places them. */
    private val waiting = ArrayList<EmsgBox>()
    private var waitingBytes = 0

    fun feed(bytes: ByteArray, offset: Int, count: Int) {
        var at = offset
        val end = offset + count
        while (at < end && !stopped) {
            val box = kept
            when {
                box != null -> {
                    val take = minOf(end - at, box.size - keptFill)
                    bytes.copyInto(box, keptFill, at, at + take)
                    keptFill += take
                    at += take
                    if (keptFill == box.size) {
                        kept = null
                        finished(keptType, box)
                    }
                }
                left > 0 -> {
                    val take = minOf((end - at).toLong(), left).toInt()
                    left -= take
                    at += take
                }
                else -> {
                    header[headerFill++] = bytes[at++]
                    begin()
                }
            }
        }
    }

    /** Reads the box header gathered so far, once it is whole. */
    private fun begin() {
        if (headerFill < 8) return
        val size32 = readU32(header, 0)
        val type = header.decodeToString(4, 8)
        if (type.any { it !in ' '..'~' }) return stop()
        val headerSize = if (size32 == 1L) 16 else 8
        if (headerFill < headerSize) return
        headerFill = 0
        val size = if (size32 == 1L) readU64(header, 8) else size32
        // A box that runs to the end of the file, or one smaller than its header, ends the reading.
        if (size == 0L || size < headerSize) return stop()
        val body = size - headerSize
        val keep = (type == "emsg" && body <= MAX_EMSG_BYTES) || (type == "moof" && decodeTime == null && body <= MAX_MOOF_BYTES)
        if (keep) {
            kept = ByteArray(body.toInt())
            keptFill = 0
            keptType = type
            if (body == 0L) {
                kept = null
                finished(type, ByteArray(0))
            }
        } else {
            left = body
        }
    }

    private fun finished(type: String, body: ByteArray) {
        when (type) {
            "emsg" -> {
                val box = EmsgBox.read(body) ?: return
                if (box.scheme !in schemes) return
                val decoded = decodeTime
                when {
                    box.version == 0 -> hand(box, startMicros)
                    decoded != null -> handPlaced(box, decoded)
                    waitingBytes + body.size <= MAX_WAITING_EMSG_BYTES -> {
                        waitingBytes += body.size
                        waiting += box
                    }
                }
            }
            "moof" -> {
                val decoded = firstDecodeTime(body) ?: return
                decodeTime = decoded
                for (box in waiting) handPlaced(box, decoded)
                waiting.clear()
            }
        }
    }

    /** Hands out a version 1 box of a segment whose first sample decodes at [decoded]. */
    private fun handPlaced(box: EmsgBox, decoded: Long) =
        hand(box, startMicros - micros(decoded, trackTimescale ?: box.timescale))

    /** Hands out [box], whose time counts from [zeroMicros] on the plan's timeline. */
    private fun hand(box: EmsgBox, zeroMicros: Long) {
        val micros = zeroMicros + micros(box.time, box.timescale)
        val duration = box.duration.takeIf { it != UNKNOWN_DURATION }?.let { micros(it, box.timescale).microseconds }
        found(micros, DashEvent(Duration.ZERO, duration, box.scheme, box.value, box.id.toString(), box.data, inband = true))
    }

    private fun stop() {
        stopped = true
        kept = null
        waiting.clear()
    }

    private companion object {
        fun micros(ticks: Long, timescale: Long): Long =
            ticks / timescale * 1_000_000 + ticks % timescale * 1_000_000 / timescale

        /** The `baseMediaDecodeTime` of the first `traf` of a `moof` body. */
        fun firstDecodeTime(moof: ByteArray): Long? {
            val traf = child(moof, 0, moof.size, "traf") ?: return null
            val tfdt = child(moof, traf.first, traf.last + 1, "tfdt") ?: return null
            if (tfdt.last + 1 - tfdt.first < 8) return null
            val version = moof[tfdt.first].toInt() and 0xFF
            return if (version == 1) {
                if (tfdt.last + 1 - tfdt.first < 12) null else readU64(moof, tfdt.first + 4)
            } else {
                readU32(moof, tfdt.first + 4)
            }
        }

        /** The body of the first child box of [type] between [from] and [to], or null. */
        fun child(bytes: ByteArray, from: Int, to: Int, type: String): IntRange? {
            var at = from
            while (at + 8 <= to) {
                val size = readU32(bytes, at)
                if (size < 8 || at + size > to) return null
                if (bytes.decodeToString(at + 4, at + 8) == type) return (at + 8) until (at + size.toInt())
                at += size.toInt()
            }
            return null
        }
    }
}

/** One `emsg` box: [time] is its delta from the segment's start in version 0, and its media time in version 1. */
internal class EmsgBox(
    val version: Int,
    val scheme: String,
    val value: String,
    val timescale: Long,
    val time: Long,
    val duration: Long,
    val id: Long,
    val data: ByteArray,
) {
    companion object {
        /** The box of [body], the bytes after its header, or null when they do not read as one. */
        fun read(body: ByteArray): EmsgBox? {
            if (body.size < 4) return null
            val version = body[0].toInt() and 0xFF
            var at = 4
            fun string(): String? {
                val end = (at until body.size).firstOrNull { body[it] == 0.toByte() } ?: return null
                return body.decodeToString(at, end).also { at = end + 1 }
            }
            fun u32(): Long? = if (at + 4 > body.size) null else readU32(body, at).also { at += 4 }
            fun u64(): Long? = if (at + 8 > body.size) null else readU64(body, at).also { at += 8 }
            return when (version) {
                0 -> {
                    val scheme = string() ?: return null
                    val value = string() ?: return null
                    val timescale = u32()?.takeIf { it > 0 } ?: return null
                    val delta = u32() ?: return null
                    val duration = u32() ?: return null
                    val id = u32() ?: return null
                    EmsgBox(0, scheme, value, timescale, delta, duration, id, body.copyOfRange(at, body.size))
                }
                1 -> {
                    val timescale = u32()?.takeIf { it > 0 } ?: return null
                    val time = u64() ?: return null
                    val duration = u32() ?: return null
                    val id = u32() ?: return null
                    val scheme = string() ?: return null
                    val value = string() ?: return null
                    EmsgBox(1, scheme, value, timescale, time, duration, id, body.copyOfRange(at, body.size))
                }
                else -> null
            }
        }
    }
}

/** The schemes of an `emsg` box whose message is an ID3 tag: the one of AOM, and the one Apple used before. */
private val ID3_SCHEMES = setOf("https://aomedia.org/emsg/ID3", "https://developer.apple.com/streaming/emsg-id3")

/**
 * [upstream], the reader of a fragmented MP4 segment of an HLS stream, with [found] called for each
 * ID3 tag in its `emsg` boxes (#1416): the microseconds from the segment's first decode time, and the
 * tag at position zero. [position] is the byte the reader stands at. The reading ends at a seek.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun readId3Boxes(upstream: MediaIo, position: Long, found: (Long, TimedMetadata) -> Unit): MediaIo =
    EmsgScanningMediaIo(
        upstream,
        EmsgScanner(ID3_SCHEMES, startMicros = 0L) { at, event -> found(at, TimedMetadata(Duration.ZERO, event.duration, event.messageData)) },
        position,
    )

private fun readU32(bytes: ByteArray, at: Int): Long =
    ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
        ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)

private fun readU64(bytes: ByteArray, at: Int): Long = (readU32(bytes, at) shl 32) or readU32(bytes, at + 4)

/**
 * [upstream] with [scanner] reading the bytes it passes on. A seek anywhere but where the reading
 * stands ends the reading, so a part of a segment read twice is not read for events twice.
 */
internal class EmsgScanningMediaIo(
    private val upstream: MediaIo,
    private val scanner: EmsgScanner,
    private var position: Long = 0L,
) : MediaIo {
    private var scanning = true

    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(into, offset, length)
        if (count > 0) {
            if (scanning) scanner.feed(into, offset, count)
            position += count
        }
        return count
    }

    override suspend fun seek(position: Long) {
        upstream.seek(position)
        if (position != this.position) scanning = false
        this.position = position
    }

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) = upstream.setWarningSink(sink)
    override fun networkBitsPerSecond(): Long? = upstream.networkBitsPerSecond()
    override fun takeRefusal(): SourceRefusal? = upstream.takeRefusal()
    override fun close() = upstream.close()
}
