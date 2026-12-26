@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.CodecId
import io.github.yuroyami.kiteffmpeg.CopyStream
import io.github.yuroyami.kiteffmpeg.FFmpegError
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.MediaByteSink
import io.github.yuroyami.kiteffmpeg.MediaSink
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteffmpeg.Packet
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.RecordingSink
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The recording of a [KiteFFmpegSource]: a Matroska file that takes a copy of each packet the source
 * reads, with no re-encode.
 *
 * The engine starts and stops a recording on its own thread while the demux worker copies packets on
 * another, so one lock guards the state. The copy streams are declared at the first packet, on the
 * demux thread, because declaring one reads the input stream's parameters, which a read may change.
 */
internal class SourceRecorder(
    private val source: MediaSource,
    private val warn: (PlaybackWarning) -> Unit,
) {
    private val lock = SynchronizedObject()
    private var recording: Recording? = null

    val path: String? get() = synchronized(lock) { recording?.path }

    /**
     * [known] is every stream index the source had when the recording started, the left out ones
     * included. [picture] is the video stream that is read, whose keyframe starts the file, or null
     * when none is: a keyframe of a stream nobody reads never comes (#1150).
     */
    fun start(path: String, streams: List<StreamInfo>, known: Set<Int>, picture: Int?) {
        begin(path, streams, known, picture) {
            // The muxer opens its file only at the first packet, so a bad path would otherwise fail
            // later, as a warning, instead of here. A file already there is left whole until then:
            // it may be the file playing, which the sink refuses when the first packet declares the
            // streams, and nothing of it may be lost before that (#471).
            createEmptyFile(path)
            MediaSink.open(path, format = "matroska")
        }
    }

    /** The same recording into [into] (#1328). It is closed when the recording ends, and stays open when this throws. */
    fun start(into: RecordingSink, streams: List<StreamInfo>, known: Set<Int>, picture: Int?) {
        val bytes = RecordingBytes(into)
        begin(into.name, streams, known, picture, bytes) { MediaSink.open(bytes, format = "matroska") }
    }

    private fun begin(
        name: String,
        streams: List<StreamInfo>,
        known: Set<Int>,
        picture: Int?,
        bytes: RecordingBytes? = null,
        open: () -> MediaSink,
    ) {
        synchronized(lock) {
            recording?.let { error("a recording to ${it.path} already runs; stop it first") }
            val sink = try {
                open()
            } catch (refusal: FFmpegException) {
                throw refusal.asRecordingRefusal(name)
            }
            bytes?.owned = true
            recording = Recording(name, sink, streams.filter { matroskaHolds(it) || it.isTimedText }, known, picture, bytes)
        }
        for (stream in streams) {
            if (stream.type != MediaType.Subtitle || matroskaHolds(stream) || stream.isTimedText) continue
            warn(PlaybackWarning.RecordingTrackLeftOut(name, TrackKind.Subtitle, stream.metadata["language"], stream.codec.name))
        }
    }

    /** Finishes the file. Throws when the file cannot be finished; the recording has ended anyway. */
    fun stop() {
        val ended = take() ?: return
        // The file holds a header at most, which no player opens, so the app hears of it (#1150).
        if (ended.isEmpty) finish(ended, reason = null) else ended.end()
    }

    /** Copies [packet] into the file when a recording runs. Called on the demux thread. */
    fun copy(packet: Packet) {
        val (ended, failure) = synchronized(lock) {
            val running = recording ?: return
            try {
                running.copy(packet, source)
                return
            } catch (failure: Exception) {
                recording = null
                running to failure
            }
        }
        val _ = runCatching { ended.end() }
        val why = if (failure is SetupRefused) {
            "the file could not be set up: ${(failure.cause ?: failure).describe()}"
        } else if (failure is LateStream) {
            "stream ${failure.index} appeared after the recording started, and a Matroska file takes no new track once it has begun"
        } else {
            // The sink's own words, not the muxer's code for a write that failed.
            "a packet could not be written: ${(ended.bytes?.failure ?: failure).describe()}"
        }
        warn(PlaybackWarning.RecordingStopped(ended.path, why))
    }

    /** Ends a recording before the read position jumps, because a file with a jump in it is not a recording. */
    fun endForSeek() {
        finish(take() ?: return, reason = "a seek moved the read position")
    }

    /** Ends a recording quietly when the source closes. Only a file that cannot be finished warns. */
    fun close() {
        finish(take() ?: return, reason = null)
    }

    private fun take(): Recording? = synchronized(lock) { recording.also { recording = null } }

    private fun finish(ended: Recording, reason: String?) {
        val failure = try {
            ended.end()
            null
        } catch (failure: Exception) {
            failure
        }
        val why = when {
            // The file holds a header at most, which no player opens, so the app hears of it (#1150).
            ended.isEmpty -> "nothing was recorded: it ended before the first picture it could start on"
            failure != null -> "the file could not be finished: ${(ended.bytes?.failure ?: failure).describe()}"
            else -> reason ?: return
        }
        warn(PlaybackWarning.RecordingStopped(ended.path, why))
    }

    private class Recording(
        val path: String,
        val sink: MediaSink,
        private val streams: List<StreamInfo>,
        private val known: Set<Int>,
        private val picture: Int?,
        val bytes: RecordingBytes?,
    ) {
        /** Finishes the file, and closes the caller's sink whether or not the muxer reached it. */
        fun end() {
            try {
                sink.close()
            } finally {
                bytes?.close()
            }
        }

        private var copies: Map<Int, CopyStream>? = null

        /** The style that each track of MP4 text gives its lines, by stream. */
        private val timedText = streams.filter { it.isTimedText }.associate { it.index to timedTextDefaultStyle(it.codecExtradata) }

        private var startMicros: Long? = null

        /** True while no packet has gone into the file. */
        val isEmpty: Boolean get() = startMicros == null

        fun copy(packet: Packet, source: MediaSource) {
            val copies = this.copies ?: declare(source).also { this.copies = it }
            val copy = copies[packet.streamIndex] ?: run {
                // A stream left out on purpose is not copied. One that appeared after the start
                // cannot join a Matroska file that has begun, and dropping its packets in silence
                // left a file with the picture only (#868).
                if (packet.streamIndex !in known) throw LateStream(packet.streamIndex)
                return
            }
            // The muxer refuses a packet with no time at all.
            val at = packet.ptsMicros ?: packet.dtsMicros ?: return
            val start = startMicros ?: run {
                // The file starts on a picture it can decode. Without a picture it starts at once.
                if (picture != null && (packet.streamIndex != picture || !packet.isKeyframe)) return
                at.also { startMicros = it }
            }
            // Read after the keyframe but timed before it: sound with no picture yet, or a picture
            // that needs frames from before the keyframe.
            if (at < start) return
            if (packet.streamIndex !in timedText) return copy.write(packet)
            val text = timedTextAsSubRip(packet.copyBytes(), timedText[packet.streamIndex]) ?: return
            val written = Packet.of(
                text.encodeToByteArray(), packet.timeBase, packet.pts, isKeyframe = true,
                duration = packet.duration.coerceAtLeast(0L), streamIndex = packet.streamIndex,
            )
            written.use(copy::write)
        }

        /**
         * The copy streams of the file. The sink refuses them when [path] is the file [source]
         * reads, through any link or spelling of it, before it writes anything there.
         */
        private fun declare(source: MediaSource): Map<Int, CopyStream> = try {
            val tags = source.metadata.filterKeys { it.lowercase() !in TAGS_OF_THE_CONTAINER }
            if (tags.isNotEmpty()) sink.setMetadata(tags)
            streams.associate { stream ->
                // A packet stream takes no language, and a sink no chapters at its end (yuroyami/KiteFFmpeg#600).
                stream.index to if (!stream.isTimedText) sink.addCopyStream(source, stream) else {
                    sink.addPacketStream(CodecId("subrip"), timeBase = stream.timeBase, streamIndex = stream.index)
                }
            }
        } catch (refusal: Exception) {
            throw SetupRefused(refusal)
        }
    }

    /** A recording the sink would not set up, as opposed to a packet it could not write. */
    private class SetupRefused(cause: Exception) : Exception(cause)

    /** A stream that appeared after the recording started, which the file cannot take. */
    private class LateStream(val index: Int) : Exception("stream $index appeared after the recording started")
}

/**
 * [into] as KiteFFmpeg writes to it. Remembers the first failure, because FFmpeg answers one with a
 * code of its own, and closes [into] once.
 */
private class RecordingBytes(private val into: RecordingSink) : MediaByteSink {
    var failure: Throwable? = null
        private set

    /** Set when the recording began. Until then the caller owns [into], and a close leaves it alone. */
    var owned = false
    private var closed = false

    override val seekable: Boolean = into.seekable

    override fun write(bytes: ByteArray, offset: Int, length: Int) = noting { into.write(bytes, offset, length) }

    override fun seek(position: Long) = noting { into.seek(position) }

    override fun close() {
        if (!owned || closed) return
        closed = true
        noting { into.close() }
    }

    private inline fun noting(block: () -> Unit) {
        try {
            block()
        } catch (thrown: Throwable) {
            if (failure == null) failure = thrown
            throw thrown
        }
    }
}

/**
 * Whether Matroska holds [stream]. Any stream it does not hold fails the file header and with it the
 * whole recording, so it is left out: a subtitle in another format, such as MP4's own text or
 * teletext, and a data stream, such as a camera's timecode or SCTE-35 (#1086). An attachment, such
 * as a font, needs a name and a media type.
 */
internal fun matroskaHolds(stream: StreamInfo): Boolean = when (stream.type) {
    MediaType.Video, MediaType.Audio -> true
    MediaType.Subtitle -> stream.codec.name in MATROSKA_SUBTITLES
    MediaType.Attachment -> !stream.metadata["filename"].isNullOrEmpty() && !stream.metadata["mimetype"].isNullOrEmpty()
    else -> false
}

/** MP4's own text, which is written as SubRip (#1843). */
private val StreamInfo.isTimedText: Boolean get() = type == MediaType.Subtitle && codec.name == "mov_text"

/** What a container says of itself, which is wrong in another one. */
private val TAGS_OF_THE_CONTAINER = setOf("major_brand", "minor_version", "compatible_brands", "encoder", "duration")

private val MATROSKA_SUBTITLES = setOf(
    "subrip", "text", "ass", "webvtt", "dvd_subtitle", "dvb_subtitle", "hdmv_pgs_subtitle", "hdmv_text_subtitle",
)

/** Creates an empty file at [path], or throws what a recording that cannot start throws. */
internal expect fun createEmptyFile(path: String)

/** Unsupported means this platform writes no files at all. Anything else is about [path]. */
private fun FFmpegException.asRecordingRefusal(path: String): RuntimeException = when (error) {
    is FFmpegError.Unsupported -> UnsupportedOperationException("this platform cannot write a recording: $message", this)
    else -> IllegalArgumentException("cannot create the recording at $path: $message", this)
}

private fun Throwable.describe(): String = message ?: this::class.simpleName ?: "unknown failure"
