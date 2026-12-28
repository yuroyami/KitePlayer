@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Chapter
import io.github.yuroyami.kiteffmpeg.DurationOrigin
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.MatroskaSegment
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.Packet
import io.github.yuroyami.kiteffmpeg.PacketReader
import io.github.yuroyami.kiteffmpeg.Program
import io.github.yuroyami.kiteffmpeg.ReadState
import io.github.yuroyami.kiteffmpeg.SeekDirection
import io.github.yuroyami.kiteffmpeg.StreamDivergence
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteffmpeg.Subtitle
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.TimedEvent
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory

/**
 * What a [KiteFFmpegSource] reads from. Every target but the web reads a blocking KiteFFmpeg
 * [MediaSource] through [BlockingInput]. The web worker reads KiteFFmpeg's asynchronous runtime, whose
 * reads suspend and so give the thread back while a live stream waits for its next segment (#568).
 *
 * The members mean what the [MediaSource] members of the same names mean.
 */
internal interface SourceInput {
    val streams: List<StreamInfo>
    val programs: List<Program>
    val formatName: String
    val durationMicros: Long?
    val durationOrigin: DurationOrigin?
    val startTimeMicros: Long
    val metadata: Map<String, String>
    val chapters: List<Chapter>
    val matroska: MatroskaSegment?
    val bitrateBps: Long?
    val isSeekable: Boolean
    val unusedOpenOptions: List<String>
    val streamDivergences: List<StreamDivergence>
    val readState: ReadState
    val recoversFromCancel: Boolean

    /** How many damaged stretches of the container the reads passed. */
    val corruptDataSkipped: Long

    /** The blocking source, which a recording reads. Null when the input has none. */
    val blocking: MediaSource?

    fun interrupt()
    fun cancelRead()
    fun pause(): Boolean
    fun resume(): Boolean

    /** A reader of [streams]. An input whose open suspends opens it at the first read or seek. */
    fun openReader(streams: List<StreamInfo>): SourceReader

    /** FFmpeg's subtitle decoder for [stream], which an image subtitle or caption track decodes with. */
    suspend fun openSubtitleCodec(stream: StreamInfo, realTime: Boolean): SubtitleCodec

    /** The video decoders of [owner]'s streams, or null for the blocking decoders [owner] opens itself. */
    fun videoDecoders(owner: KiteFFmpegSource): List<VideoDecoderFactory>? = null

    /** The audio decoders of [owner]'s streams, or null for the blocking decoders [owner] opens itself. */
    fun audioDecoders(owner: KiteFFmpegSource): List<AudioDecoderFactory>? = null

    fun close()
}

/** The packet reader of a [SourceInput]. The members mean what the [PacketReader] members mean. */
internal interface SourceReader {
    suspend fun read(): SourcePacket?
    suspend fun seek(micros: Long, direction: SeekDirection)

    /** Changes the streams the reader delivers. An input whose change suspends applies it before the next read or seek. */
    fun reselect(streams: List<StreamInfo>)

    fun close()
}

/** One packet a [SourceReader] read, before the source dates it for the engine. */
internal interface SourcePacket {
    val streamIndex: Int
    val ptsMicros: Long?
    val dtsMicros: Long?
    val isKeyframe: Boolean

    /** When an RTSP or RTP sender captured it by its own clock, or null, as in the async module of the web, which has neither. */
    val captureTimeMicros: Long? get() = null
    val sizeBytes: Int
    val newContainerTags: Map<String, String>?
    val newStreamTags: Map<String, String>?
    val newStreams: List<StreamInfo>?
    val newPrograms: List<Program>?

    /** Whether FFmpeg says that part of this packet is missing. */
    val isDamaged: Boolean

    /** Whether [isDamaged] tells only that one segment ended and another began, which is no damage. */
    var isAtJoint: Boolean

    /** The packet's payload. */
    suspend fun payload(): ByteArray

    /** A second packet with the same data, which the caller owns. */
    suspend fun duplicate(): SourcePacket

    /** The packet as the engine sees it, which takes over this packet and closes it. */
    fun toPlayer(
        mapper: TimestampMapper,
        index: Int? = null,
        newStreams: List<PlayerStreamInfo>? = null,
        newPrograms: List<MediaProgram>? = null,
        newContainerTags: Map<String, String>? = null,
        newTimedEvents: List<TimedEvent>? = null,
    ): PlayerPacket

    fun close()
}

/** A blocking KiteFFmpeg [MediaSource] as a [SourceInput]. */
internal class BlockingInput(override val blocking: MediaSource) : SourceInput {
    override val streams: List<StreamInfo> get() = blocking.streams
    override val programs: List<Program> get() = blocking.programs
    override val formatName: String get() = blocking.formatName
    override val durationMicros: Long? get() = blocking.durationMicros
    override val durationOrigin: DurationOrigin? get() = blocking.durationOrigin
    override val startTimeMicros: Long get() = blocking.startTimeMicros
    override val metadata: Map<String, String> get() = blocking.metadata
    override val chapters: List<Chapter> get() = blocking.chapters
    override val matroska: MatroskaSegment? get() = blocking.matroska
    override val bitrateBps: Long? get() = blocking.bitrateBps
    override val isSeekable: Boolean get() = blocking.isSeekable
    override val unusedOpenOptions: List<String> get() = blocking.unusedOpenOptions
    override val streamDivergences: List<StreamDivergence> get() = blocking.streamDivergences
    override val readState: ReadState get() = blocking.readState
    override val recoversFromCancel: Boolean get() = blocking.recoversFromCancel
    override val corruptDataSkipped: Long get() = blocking.corruptDataSkipped

    override fun interrupt() = blocking.interrupt()
    override fun cancelRead() = blocking.cancelRead()
    override fun pause(): Boolean = blocking.pause()
    override fun resume(): Boolean = blocking.resume()
    override fun openReader(streams: List<StreamInfo>): SourceReader = BlockingReader(blocking.openPacketReader(streams))

    override suspend fun openSubtitleCodec(stream: StreamInfo, realTime: Boolean): SubtitleCodec =
        BlockingSubtitleCodec(blocking.openSubtitleDecoder(stream, realTime))
    override fun close() = blocking.close()
}

private class BlockingReader(private val reader: PacketReader) : SourceReader {
    override suspend fun read(): SourcePacket? = reader.read()?.let(::BlockingPacket)

    override suspend fun seek(micros: Long, direction: SeekDirection) =
        reader.seek(micros, direction)

    override fun reselect(streams: List<StreamInfo>) = reader.reselect(streams)
    override fun close() = reader.close()
}

/** A blocking [Packet]. The recorder reads [native]. */
internal class BlockingPacket(val native: Packet) : SourcePacket {
    override val streamIndex: Int get() = native.streamIndex
    override val ptsMicros: Long? get() = native.ptsMicros
    override val dtsMicros: Long? get() = native.dtsMicros
    override val isKeyframe: Boolean get() = native.isKeyframe
    override val captureTimeMicros: Long? get() = native.captureTimeMicros
    override val sizeBytes: Int get() = native.sizeBytes
    override val newContainerTags: Map<String, String>? get() = native.newContainerTags
    override val newStreamTags: Map<String, String>? get() = native.newStreamTags
    override val newStreams: List<StreamInfo>? get() = native.newStreams
    override val newPrograms: List<Program>? get() = native.newPrograms
    override val isDamaged: Boolean get() = native.isDamaged
    override var isAtJoint: Boolean = false

    override suspend fun payload(): ByteArray = native.copyBytes()
    override suspend fun duplicate(): SourcePacket = BlockingPacket(native.copy()).also { it.isAtJoint = isAtJoint }

    override fun toPlayer(
        mapper: TimestampMapper,
        index: Int?,
        newStreams: List<PlayerStreamInfo>?,
        newPrograms: List<MediaProgram>?,
        newContainerTags: Map<String, String>?,
        newTimedEvents: List<TimedEvent>?,
    ): PlayerPacket =
        KiteFFmpegPacket(native, mapper, newStreams, newPrograms, index, newContainerTags, newTimedEvents, isAtJoint)

    override fun close() = native.close()
}

/** FFmpeg's subtitle decoder of one stream, as the image subtitle and caption decoders use it. */
internal interface SubtitleCodec {
    val streamIndex: Int
    suspend fun decode(packet: PlayerPacket): Subtitle?
    suspend fun drain(): Subtitle?
    suspend fun flush()
    fun close()
}

private class BlockingSubtitleCodec(private val decoder: io.github.yuroyami.kiteffmpeg.SubtitleDecoder) : SubtitleCodec {
    override val streamIndex: Int get() = decoder.stream.index
    override suspend fun decode(packet: PlayerPacket): Subtitle? = decoder.decode((packet as KiteFFmpegPacket).native)
    override suspend fun drain(): Subtitle? = decoder.drain()
    override suspend fun flush() = decoder.flush()
    override fun close() = decoder.close()
}
