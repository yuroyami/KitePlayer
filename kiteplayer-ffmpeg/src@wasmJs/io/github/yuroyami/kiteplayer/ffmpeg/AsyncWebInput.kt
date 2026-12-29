@file:OptIn(KiteFFmpegLowLevelApi::class, kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.AsyncMediaByteOpener
import io.github.yuroyami.kiteffmpeg.AsyncMediaByteSource
import io.github.yuroyami.kiteffmpeg.AsyncMediaInfo
import io.github.yuroyami.kiteffmpeg.AsyncMediaRuntime
import io.github.yuroyami.kiteffmpeg.AsyncMediaSource
import io.github.yuroyami.kiteffmpeg.AsyncPacket
import io.github.yuroyami.kiteffmpeg.AsyncPacketReader
import io.github.yuroyami.kiteffmpeg.AsyncSubtitleDecoder
import io.github.yuroyami.kiteffmpeg.Chapter
import io.github.yuroyami.kiteffmpeg.DurationOrigin
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.MatroskaSegment
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteffmpeg.PacketSideDataType
import io.github.yuroyami.kiteffmpeg.Program
import io.github.yuroyami.kiteffmpeg.ReadState
import io.github.yuroyami.kiteffmpeg.SeekDirection
import io.github.yuroyami.kiteffmpeg.StreamDivergence
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteffmpeg.Subtitle
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TimedEvent
import io.github.yuroyami.kiteplayer.internal.webWorkDispatcher
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import io.github.yuroyami.kiteffmpeg.dsl.DemuxOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Opens an item's reader through KiteFFmpeg's async runtime (#568). A read that waits for the
 * network, or for the next segment of a live playlist, suspends the C call and gives the thread back
 * to the rest of the player, which in a web worker is the whole player.
 */
internal class AsyncReaderOpener(private val runtime: AsyncMediaRuntime) : ReaderOpener {
    override suspend fun open(io: MediaIo, options: DemuxOptions, hls: HlsOpen?, lifetime: Job): SourceInput {
        val related = hls?.related
        val source = runtime.open(
            MediaIoByteSource(io, lifetime),
            options,
            url = hls?.url,
            mimeType = if (hls != null) HLS_MEDIA_TYPE else null,
            nestedOpener = related?.let { open ->
                object : AsyncMediaByteOpener {
                    override suspend fun open(url: String): AsyncMediaByteSource? =
                        open(url, 0L, null)?.let { MediaIoByteSource(it, lifetime) }

                    // FFmpeg's byte range segment, so its first request asks for the range only (#871).
                    override suspend fun open(url: String, offset: Long, length: Long?): AsyncMediaByteSource? =
                        open(url, offset, length)?.let { MediaIoByteSource(it, lifetime) }
                }
            },
        )
        return AsyncInput(source, runtime)
    }
}

/**
 * The engine's [MediaIo] as KiteFFmpeg's async byte source. Each read runs until [lifetime] is
 * cancelled, which the source's interrupt does. A reader's 0, "nothing yet", is waited out here,
 * because the async runtime takes at least one byte or the end.
 */
internal class MediaIoByteSource(private val io: MediaIo, private val lifetime: Job) : AsyncMediaByteSource {
    override val seekable: Boolean get() = io.seekable
    override val location: String? get() = io.location

    override suspend fun size(): Long? = io.size

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            val got = untilInterrupted { io.read(into, offset, length) }
            if (got != 0 || length == 0) return got
            delay(EMPTY_READ_PAUSE_MS)
        }
    }

    override suspend fun seek(position: Long) = untilInterrupted { io.seek(position) }

    override suspend fun takeTags(): Map<String, String>? = io.takeTags()

    override suspend fun close() = io.close()

    /** Runs [block], and ends it when [lifetime] is cancelled. */
    private suspend fun <T> untilInterrupted(block: suspend () -> T): T {
        if (lifetime.isCancelled) throw CancellationException("the media source was interrupted")
        return coroutineScope {
            val work = async { block() }
            val stop = lifetime.invokeOnCompletion { cause -> if (cause != null) work.cancel(CancellationException("the media source was interrupted")) }
            try {
                work.await()
            } finally {
                stop.dispose()
            }
        }
    }

    private companion object {
        /** How long a reader that answered "nothing yet" rests before it is asked again. */
        const val EMPTY_READ_PAUSE_MS = 5L
    }
}

/**
 * KiteFFmpeg's async source as a [SourceInput] (#568).
 *
 * The engine calls `selectStreams`, `close` and a packet's `close` without suspending, and the
 * runtime's calls suspend. So the reader opens at its first read, a change of streams waits for the
 * next read, and every close runs in [scope] on the worker's one thread. A close that fails, for a
 * runtime that already closed, has nothing left to free.
 */
internal class AsyncInput(private val source: AsyncMediaSource, private val runtime: AsyncMediaRuntime) : SourceInput {

    /** Where the closes run. It is never cancelled, so every close runs to its end. */
    internal val scope = CoroutineScope(SupervisorJob() + webWorkDispatcher + CoroutineExceptionHandler { _, _ -> })

    /** The container as the last read left it, kept after the close for the engine's last reads. */
    private var snapshot: AsyncMediaInfo = source.info

    internal fun refresh() {
        if (closed) return
        snapshot = source.info
    }

    private var closed = false

    override val streams: List<StreamInfo> get() = snapshot.streams
    override val programs: List<Program> get() = snapshot.programs
    override val formatName: String get() = snapshot.formatName
    override val durationMicros: Long? get() = snapshot.durationMicros
    override val durationOrigin: DurationOrigin? get() = snapshot.durationOrigin
    override val startTimeMicros: Long get() = snapshot.startTimeMicros
    override val metadata: Map<String, String> get() = snapshot.metadata
    override val chapters: List<Chapter> get() = snapshot.chapters
    override val matroska: MatroskaSegment? get() = snapshot.matroska
    override val bitrateBps: Long? get() = snapshot.bitrateBps
    override val isSeekable: Boolean get() = snapshot.isSeekable
    override val unusedOpenOptions: List<String> get() = snapshot.unusedOpenOptions
    override val streamDivergences: List<StreamDivergence> get() = source.streamDivergences
    override val readState: ReadState get() = source.readState
    override val recoversFromCancel: Boolean get() = source.recoversFromCancel
    override val corruptDataSkipped: Long get() = source.corruptDataSkipped
    override val blocking: MediaSource? get() = null

    override fun interrupt() = source.interrupt()
    override fun cancelRead() = source.cancelRead()

    // RTSP and RTMP are the only inputs a pause reaches, and the web reads neither.
    override fun pause(): Boolean = false
    override fun resume(): Boolean = false

    override fun openReader(streams: List<StreamInfo>): SourceReader = AsyncReader(this, source, streams)

    override suspend fun openSubtitleCodec(stream: StreamInfo, realTime: Boolean): SubtitleCodec =
        AsyncSubtitleCodec(source.openSubtitleDecoder(stream, realTime), stream.index, scope)

    override fun videoDecoders(owner: KiteFFmpegSource): List<VideoDecoderFactory> =
        listOf(AsyncVideoDecoderFactory(owner, source, runtime, scope))

    override fun audioDecoders(owner: KiteFFmpegSource): List<AudioDecoderFactory> =
        listOf(AsyncAudioDecoderFactory(owner, source, scope))

    override fun close() {
        if (closed) return
        closed = true
        scope.launch { source.close() }
    }
}

private class AsyncReader(
    private val input: AsyncInput,
    private val source: AsyncMediaSource,
    initial: List<StreamInfo>,
) : SourceReader {

    private var reader: AsyncPacketReader? = null

    /** The streams to open the reader with, or to change to before the next read or seek. */
    private var selection: List<StreamInfo>? = initial

    /** The streams whose packets carry WebVTT cue settings beside their text. */
    private var webVtt: Set<Int> = emptySet()

    private var closed = false

    private suspend fun ready(): AsyncPacketReader {
        check(!closed) { "the packet reader is closed" }
        val wanted = selection
        selection = null
        val open = reader
        if (open == null) {
            val opened = source.openPacketReader(checkNotNull(wanted))
            reader = opened
            webVtt = webVttOf(wanted)
            return opened
        }
        if (wanted != null) {
            open.reselect(wanted)
            webVtt = webVttOf(wanted)
        }
        return open
    }

    override suspend fun read(): SourcePacket? {
        val packet = ready().read() ?: return null
        input.refresh()
        return try {
            AsyncSourcePacket.read(packet, webVtt = packet.streamIndex in webVtt, scope = input.scope)
        } catch (failure: Throwable) {
            input.scope.launch { packet.close() }
            throw failure
        }
    }

    override suspend fun seek(micros: Long, direction: SeekDirection) {
        ready().seek(micros, direction)
        input.refresh()
    }

    override fun reselect(streams: List<StreamInfo>) {
        selection = streams
    }

    override fun close() {
        if (closed) return
        closed = true
        val open = reader ?: return
        reader = null
        input.scope.launch { open.close() }
    }

    private fun webVttOf(streams: List<StreamInfo>): Set<Int> =
        streams.filter { it.type == MediaType.Subtitle && it.codec.name == "webvtt" }.mapTo(HashSet()) { it.index }
}

/**
 * A packet of the async runtime, with its payload read into Kotlin memory as it is read. The engine
 * reads a packet's bytes without suspending, for the browser's own decoder among others. FFmpeg's
 * decoders take [native] itself.
 */
internal class AsyncSourcePacket private constructor(
    val native: AsyncPacket,
    private val bytes: ByteArray,
    private val sideData: Map<PacketSideDataType, ByteArray>,
    private val scope: CoroutineScope,
) : SourcePacket {
    override val streamIndex: Int = native.streamIndex
    override val ptsMicros: Long? = native.ptsMicros
    override val dtsMicros: Long? = native.dtsMicros
    val durationMicros: Long? = native.durationMicros
    override val isKeyframe: Boolean = native.isKeyframe
    override val sizeBytes: Int = native.sizeBytes
    val bytePosition: Long = native.bytePosition
    override val newContainerTags: Map<String, String>? = native.newContainerTags
    override val newStreamTags: Map<String, String>? = native.newStreamTags
    override val newStreams: List<StreamInfo>? = native.newStreams
    override val newPrograms: List<Program>? = native.newPrograms
    override val isDamaged: Boolean = native.isDamaged
    override var isAtJoint: Boolean = false

    override suspend fun payload(): ByteArray = bytes.copyOf()

    fun bytesCopy(): ByteArray = bytes.copyOf()

    /** The first [count] bytes, or all of a shorter packet. */
    fun header(count: Int): ByteArray = bytes.copyOf(minOf(count, bytes.size))

    override suspend fun duplicate(): SourcePacket =
        AsyncSourcePacket(native.copy(), bytes, sideData, scope).also { it.isAtJoint = isAtJoint }

    fun sideData(type: PacketSideDataType): ByteArray? = sideData[type]

    override fun toPlayer(
        mapper: TimestampMapper,
        index: Int?,
        newStreams: List<PlayerStreamInfo>?,
        newPrograms: List<MediaProgram>?,
        newContainerTags: Map<String, String>?,
        newTimedEvents: List<TimedEvent>?,
    ): PlayerPacket = AsyncPlayerPacket(this, mapper, index, newStreams, newPrograms, newContainerTags, newTimedEvents)

    override fun close() {
        scope.launch { native.close() }
    }

    fun copyInto(destination: ByteArray, destinationOffset: Int, offset: Int, length: Int): Int {
        val count = minOf(length, bytes.size - offset).coerceAtLeast(0)
        bytes.copyInto(destination, destinationOffset, offset, offset + count)
        return count
    }

    companion object {
        private val WEB_VTT_SIDE_DATA = listOf(PacketSideDataType.WebVttSettings, PacketSideDataType.WebVttIdentifier)

        suspend fun read(packet: AsyncPacket, webVtt: Boolean, scope: CoroutineScope): AsyncSourcePacket {
            val bytes = packet.copyBytes()
            val sideData = if (!webVtt) emptyMap() else buildMap {
                for (type in WEB_VTT_SIDE_DATA) packet.sideData(type)?.let { put(type, it) }
            }
            return AsyncSourcePacket(packet, bytes, sideData, scope)
        }
    }
}

/** [AsyncSourcePacket] as the engine sees it, on the engine's timeline. */
internal class AsyncPlayerPacket(
    val packet: AsyncSourcePacket,
    private val mapper: TimestampMapper,
    private val index: Int?,
    override val newStreams: List<PlayerStreamInfo>?,
    override val newPrograms: List<MediaProgram>?,
    override val newContainerTags: Map<String, String>?,
    override val newTimedEvents: List<TimedEvent>?,
) : PlayerPacket, SideDataPacket {
    override val streamIndex: Int get() = index ?: packet.streamIndex
    override val pts: Pts? get() = mapper.mapTimestamp(packet.ptsMicros, packet.streamIndex)
    override val dts: Pts? get() = mapper.mapTimestamp(packet.dtsMicros, packet.streamIndex)
    override val duration: Pts? get() = mapper.mapDuration(packet.durationMicros)
    override val isKeyframe: Boolean get() = packet.isKeyframe
    override val sizeBytes: Int get() = packet.sizeBytes
    override val bytePosition: Long? get() = packet.bytePosition.takeIf { it >= 0 }

    override fun copyBytes(): ByteArray = packet.bytesCopy()

    override fun copyInto(destination: ByteArray, destinationOffset: Int, offset: Int, length: Int): Int =
        packet.copyInto(destination, destinationOffset, offset, length)

    override fun sideData(type: PacketSideDataType): ByteArray? = packet.sideData(type)

    override fun close() = packet.close()
}

/** FFmpeg's subtitle decoder of the async runtime. */
private class AsyncSubtitleCodec(
    private val decoder: AsyncSubtitleDecoder,
    override val streamIndex: Int,
    private val scope: CoroutineScope,
) : SubtitleCodec {
    override suspend fun decode(packet: PlayerPacket): Subtitle? = decoder.decode((packet as AsyncPlayerPacket).packet.native)
    override suspend fun drain(): Subtitle? = decoder.drain()
    override suspend fun flush() = decoder.flush()
    override fun close() {
        scope.launch { decoder.close() }
    }
}
