@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Chapter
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
import io.github.yuroyami.kiteffmpeg.Rational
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
    /** The tags and the chapters of the source as the player shows them, on the clock of its packets. */
    private val tags: () -> Map<String, String>,
    private val chapters: () -> List<Chapter>,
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
        var wasEmpty = false
        begin(path, streams, known, picture, discard = { if (wasEmpty) deleteFile(path) }) {
            // The muxer opens its file only at the first packet, so a bad path would otherwise fail
            // later, as a warning, instead of here. A file already there is left whole until then:
            // it may be the file playing, which the sink refuses when the first packet declares the
            // streams, and nothing of it may be lost before that (#471).
            wasEmpty = createEmptyFile(path)
            MediaSink.open(path, format = "matroska")
        }
    }

    /** The same recording into [into] (#1328). It is closed when the recording ends, and stays open when this throws. */
    fun start(into: RecordingSink, streams: List<StreamInfo>, known: Set<Int>, picture: Int?) {
        val bytes = RecordingBytes(into)
        begin(into.name, streams, known, picture, bytes) { MediaSink.open(bytes, format = "matroska") }
    }

    /** Goes on in a new file at [path] from the next keyframe on (#1537). [now] lists the streams there are by then. */
    fun split(path: String, now: () -> RecordedStreams) = splitWith {
        var wasEmpty = false
        val streams = now()
        make(path, streams.all, streams.known, streams.picture, null, discard = { if (wasEmpty) deleteFile(path) }) {
            wasEmpty = createEmptyFile(path)
            MediaSink.open(path, format = "matroska")
        }
    }

    /** The same into the sink that [next] opens. */
    fun split(next: () -> RecordingSink, now: () -> RecordedStreams) = splitWith {
        val into = next()
        val bytes = RecordingBytes(into)
        val streams = now()
        try {
            make(into.name, streams.all, streams.known, streams.picture, bytes, {}) { MediaSink.open(bytes, format = "matroska") }
        } catch (failure: Throwable) {
            val _ = runCatching { into.close() }
            throw failure
        }
    }

    private fun splitWith(open: () -> Recording) = synchronized(lock) {
        val running = checkNotNull(recording) { "no recording runs" }
        running.next = open
    }

    private fun begin(
        name: String,
        streams: List<StreamInfo>,
        known: Set<Int>,
        picture: Int?,
        bytes: RecordingBytes? = null,
        discard: () -> Unit = {},
        open: () -> MediaSink,
    ) {
        synchronized(lock) {
            recording?.let { error("a recording to ${it.path} already runs; stop it first") }
            recording = make(name, streams, known, picture, bytes, discard, open)
        }
        for (stream in streams) {
            if (stream.type != MediaType.Subtitle || matroskaHolds(stream) || stream.isTimedText) continue
            warn(PlaybackWarning.RecordingTrackLeftOut(name, TrackKind.Subtitle, stream.metadata["language"], stream.codec.name))
        }
    }

    private fun make(
        name: String,
        streams: List<StreamInfo>,
        known: Set<Int>,
        picture: Int?,
        bytes: RecordingBytes?,
        discard: () -> Unit,
        open: () -> MediaSink,
    ): Recording {
        val sink = try {
            open()
        } catch (refusal: FFmpegException) {
            throw refusal.asRecordingRefusal(name)
        }
        bytes?.owned = true
        return Recording(name, sink, streams.filter { matroskaHolds(it) || it.isTimedText }, known, picture, bytes, tags, chapters, discard)
    }

    /**
     * Finishes the file. Throws when the file cannot be finished or holds nothing, which no player opens (#1150). The
     * recording has ended anyway.
     */
    fun stop() {
        val ended = take() ?: return
        val failure = runCatching { ended.end() }.exceptionOrNull()
        if (ended.isEmpty) throw IllegalStateException(NOTHING_RECORDED, failure)
        failure?.let { throw it }
    }

    /**
     * Copies [packet] into the file when a recording runs. Called on the demux thread. [arrivedAt] is the time
     * in microseconds that the packet plays at when its own time says nothing, as with a camera's pictures (#1803).
     */
    fun copy(packet: Packet, arrivedAt: Long? = null) = write { running ->
        if (arrivedAt == null) return@write goOn(running, packet).copy(packet, source)
        val dated = Packet.of(
            packet.copyBytes(), Rational(1, 1_000_000), arrivedAt, arrivedAt,
            isKeyframe = packet.isKeyframe, duration = 0L, streamIndex = packet.streamIndex,
        )
        dated.use { goOn(running, it).copy(it, source) }
    }

    /** The recording that takes [packet]: [running], or the next file when that begins with this packet (#1537). */
    private fun goOn(running: Recording, packet: Packet): Recording {
        val next = running.next ?: return running
        if (running.isEmpty || !running.mayEndBefore(packet)) return running
        running.next = null
        return next().also {
            it.before = running
            recording = it
        }
    }

    /** Lets the file have what the viewer saw, up to [micros] of the container's time (#1842). */
    fun recordUpTo(micros: Long) = write { it.recordUpTo(micros) }

    private fun write(step: (Recording) -> Unit) {
        val (ended, failure) = synchronized(lock) {
            val running = recording ?: return
            try {
                step(running)
                return
            } catch (failure: Exception) {
                // The next file may have begun in this step.
                val ended = recording ?: running
                recording = null
                ended to failure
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

    /**
     * The read position jumps. A recording of what is read ends, because a file with a jump in it is not a
     * recording. One of what the viewer watches goes on: the reads only go back for it (#1842).
     */
    fun readsMoved() {
        val ended = synchronized(lock) {
            if (recording?.readsMoved() == true) return
            take()
        }
        finish(ended ?: return, reason = "a seek moved the read position")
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
            ended.isEmpty -> NOTHING_RECORDED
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
        private val tags: () -> Map<String, String>,
        private val chapters: () -> List<Chapter>,
        /** Takes the file away again when nothing went into it. */
        private val discard: () -> Unit,
    ) {
        /** Begins the file after this one, once the next keyframe comes (#1537). */
        var next: (() -> Recording)? = null

        /** The file before this one, while sound of before this one's first picture can still arrive. */
        var before: Recording? = null

        /** Whether another file can begin with [packet]. */
        fun mayEndBefore(packet: Packet): Boolean =
            if (picture == null) packet.streamIndex in copied else packet.streamIndex == picture && packet.isKeyframe

        /** Gives the file before this one the sound that is its own, and ends it when no more can come. */
        private fun finishBefore(packet: Packet, at: Long, start: Long) {
            val earlier = before ?: return
            if (at < start) {
                // A picture of before the keyframe is made from it, so the earlier file could not show it.
                if (packet.streamIndex != picture && packet.streamIndex in earlier.copied) earlier.write(packet)
            } else if (at - start > LATE_SOUND_US) {
                before = null
                earlier.end()
            }
        }

        /** Finishes the file, and closes the caller's sink whether or not the muxer reached it. */
        fun end() {
            val earlier = before
            before = null
            try {
                earlier?.end()
            } finally {
                endThis()
            }
        }

        private fun endThis() {
            try {
                writeWatched()
                writeEarly()
            } finally {
                early.forEach { it.close() }
                early.clear()
                waiting.forEach { it.close() }
                waiting.clear()
                try {
                    if (!isEmpty) nameChapters()
                    sink.close()
                } finally {
                    bytes?.close()
                    if (isEmpty) discard()
                }
            }
        }

        /**
         * Gives the file the chapters of the part it holds, whose end is known only now (#1843). A sink that cannot go back takes
         * none at its end. A file without its chapters is still a recording, so a refusal ends nothing.
         */
        private fun nameChapters() {
            val start = startMicros ?: return
            if (bytes?.seekable == false) return
            val inside = chapters().filter { it.startMicros < endMicros && it.endMicros > start }.map {
                Chapter(it.id, (it.startMicros - start).coerceAtLeast(0L), minOf(it.endMicros, endMicros) - start, it.metadata)
            }
            if (inside.isNotEmpty()) try {
                sink.setChapters(inside)
            } catch (refusal: FFmpegException) {
                io.github.yuroyami.kiteplayer.KiteLog.log("KiteFFmpeg", "the recording has no chapters: ${refusal.message}")
            }
        }

        /** What was on the screen as the recording began, or null for a recording of what is read (#1842). */
        private var fromMicros: Long? = null
        private var upToMicros = Long.MIN_VALUE

        /** True once the reads went back to [fromMicros]. What came before is from far ahead. */
        private var readsWentBack = false

        /** True when no later keyframe can be the start. */
        private var startIsFinal = false

        /** The packets taken of each stream, because the reads can go back again. */
        private val taken = HashMap<Int, TakenPackets>()

        /** What was read and not watched yet, in the order it was read. */
        private val waiting = ArrayDeque<Packet>()

        fun recordUpTo(micros: Long) {
            if (fromMicros == null) fromMicros = micros
            upToMicros = micros
            if (startIsFinal) writeWatched()
        }

        /** False when this is a recording of what is read, which a jump ends. */
        fun readsMoved(): Boolean {
            if (fromMicros == null) return false
            readsWentBack = true
            taken.values.forEach { it.startPass() }
            return true
        }

        private fun writeWatched() {
            if (startMicros == null) return
            val later = ArrayList<Packet>()
            // A picture that waits keeps back those after it, which are made from it.
            val held = HashSet<Int>()
            try {
                while (waiting.isNotEmpty()) {
                    val packet = waiting.removeFirst()
                    if (packet.streamIndex in held || packet.order > upToMicros) {
                        held += packet.streamIndex
                        later += packet
                    } else {
                        packet.use(::write)
                    }
                }
            } finally {
                waiting.addAll(0, later)
            }
        }

        private fun takeWatched(packet: Packet, from: Long) {
            if (!readsWentBack) return
            val stream = packet.streamIndex
            val order = packet.order
            val at = packet.ptsMicros ?: packet.dtsMicros ?: return
            if (!taken.getOrPut(stream, ::TakenPackets).add(at, packet.sizeBytes)) return
            if (!startIsFinal) {
                if (picture == null) {
                    if (at + (packet.durationMicros ?: 0L) <= from) return
                    startMicros = at
                    startIsFinal = true
                } else if (stream == picture && packet.isKeyframe && (at <= from || startMicros == null)) {
                    startMicros = at
                    waiting.removeAll { early ->
                        (early.streamIndex == picture || (early.ptsMicros ?: early.order) < at).also { if (it) early.close() }
                    }
                }
                if (stream == picture && startMicros != null && order > from) startIsFinal = true
            }
            // Sound of before the first keyframe waits to know where that is.
            val start = startMicros
            if (if (start == null) stream == picture else at < start) return
            waiting += packet.copy()
            if (startIsFinal) writeWatched()
        }

        private val Packet.order: Long get() = dtsMicros ?: ptsMicros ?: Long.MIN_VALUE

        /** Declared at the first packet written, because from then on a file that was at [path] is lost. */
        private var copies: Map<Int, CopyStream>? = null
        private var source: MediaSource? = null
        private val copied = streams.map { it.index }.toSet()

        /** The style that each track of MP4 text gives its lines, by stream. */
        private val timedText = streams.filter { it.isTimedText }.associate { it.index to timedTextDefaultStyle(it.codecExtradata) }

        private var startMicros: Long? = null

        /** Where the last packet written ends. */
        private var endMicros = Long.MIN_VALUE

        /** True while no packet has gone into the file. */
        var isEmpty = true
            private set

        fun copy(packet: Packet, source: MediaSource) {
            this.source = source
            if (packet.streamIndex !in copied) {
                // A stream left out on purpose is not copied. One that appeared after the start
                // cannot join a Matroska file that has begun, and dropping its packets in silence
                // left a file with the picture only (#868).
                if (packet.streamIndex !in known) throw LateStream(packet.streamIndex)
                return
            }
            // The muxer refuses a packet with no time at all.
            val at = packet.ptsMicros ?: packet.dtsMicros ?: return
            fromMicros?.let { return takeWatched(packet, it) }
            val start = startMicros ?: run {
                // The file starts on a picture it can decode. Without a picture it starts at once.
                if (picture != null && (packet.streamIndex != picture || !packet.isKeyframe)) return
                at.also { startMicros = it }
            }
            finishBefore(packet, at, start)
            // Read after the keyframe but timed before it: sound with no picture yet, or a picture
            // that needs frames from before the keyframe.
            if (at < start) return
            write(packet)
        }

        /**
         * AAC sound that states its format in each packet and not in the stream, as MPEG-TS has it. Matroska wants it in the
         * header, where FFmpeg writes it later, which a sink that cannot go back does not let it. So the file then
         * begins once each such stream gave a packet, and has what the packet says (#1537).
         */
        private val unsaid = if (bytes?.seekable != false) mutableSetOf() else {
            streams.filter { it.codec.name == "aac" && it.codecExtradata?.isNotEmpty() != true }.mapTo(HashSet()) { it.index }
        }
        private val saidByPackets = HashMap<Int, ByteArray>()

        /** What was read before the file could begin. */
        private val early = ArrayList<Packet>()

        private fun write(packet: Packet) {
            if (copies == null && unsaid.isNotEmpty()) {
                if (packet.streamIndex in unsaid) adtsConfig(packet.copyBytes())?.let {
                    saidByPackets[packet.streamIndex] = it
                    unsaid -= packet.streamIndex
                }
                early += packet.copy()
                val waited = (packet.ptsMicros ?: packet.order) - (early.first().ptsMicros ?: early.first().order)
                if (unsaid.isEmpty() || waited > LATE_SOUND_US) writeEarly()
                return
            }
            writeNow(packet)
        }

        /** Begins the file with what waited. A sound that said nothing by then is left out. */
        private fun writeEarly() {
            val waited = early.toList()
            early.clear()
            try {
                waited.filter { it.streamIndex !in unsaid }.forEach(::writeNow)
            } finally {
                waited.forEach { it.close() }
            }
        }

        private fun writeNow(packet: Packet) {
            val copies = this.copies ?: declare(checkNotNull(source), packet).also { this.copies = it }
            val copy = copies[packet.streamIndex] ?: return
            isEmpty = false
            packet.ptsMicros?.let { endMicros = maxOf(endMicros, it + (packet.durationMicros ?: 0L)) }
            if (packet.streamIndex in saidByPackets) {
                val sound = packet.copyBytes()
                val bare = Packet.of(
                    sound.copyOfRange(adtsHeaderSize(sound), sound.size), packet.timeBase, packet.pts, isKeyframe = true,
                    duration = packet.duration.coerceAtLeast(0L), streamIndex = packet.streamIndex,
                )
                return bare.use(copy::write)
            }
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
         * reads, through any link or spelling of it, before it writes anything there. A camera's
         * [first] packet counts in units of its own, which its copy stream takes for all of them.
         */
        private fun declare(source: MediaSource, first: Packet): Map<Int, CopyStream> = try {
            val tags = this.tags().filterKeys { it.lowercase() !in TAGS_OF_THE_CONTAINER }
            if (tags.isNotEmpty()) sink.setMetadata(tags)
            streams.filter { it.index !in unsaid }.associate { stream ->
                stream.index to when {
                    stream.isTimedText -> sink.addPacketStream(
                        CodecId("subrip"), timeBase = stream.timeBase, streamIndex = stream.index,
                        language = stream.language, title = stream.title, disposition = stream.disposition,
                    )
                    stream.index in saidByPackets -> sink.addPacketStream(
                        stream.codec, saidByPackets[stream.index], null, stream.audio, stream.timeBase, stream.index,
                        stream.language, stream.title, stream.disposition,
                    )
                    first.streamIndex == stream.index && first.timeBase != stream.timeBase -> sink.addPacketStream(
                        stream.codec, stream.codecExtradata, stream.video, stream.audio, first.timeBase, stream.index,
                        stream.language, stream.title, stream.disposition,
                    )
                    else -> sink.addCopyStream(source, stream)
                }
            }
        } catch (refusal: Exception) {
            throw SetupRefused(refusal)
        }
    }

    /**
     * The packets taken of one stream, told apart by the times they are shown at. A decode time says it in one number,
     * but after a seek FFmpeg gives the first packets of a Matroska film none, and the pictures shown before
     * those were then left out. Packets can share a time, as TrueHD sound in Matroska and two lines of text
     * that begin together do, so those of one time and one size are counted, and each pass of the reads
     * counts them again. The times of the last [REACH_US] are kept, and older ones count as taken.
     */
    private class TakenPackets {
        private data class Mark(val micros: Long, val bytes: Int)

        private class Count(var taken: Int = 0, var inThisPass: Int = 0)

        private val recent = LinkedHashMap<Mark, Count>()
        private var newest = Long.MIN_VALUE

        /** The reads went back, so what they meet again was taken. */
        fun startPass() = recent.values.forEach { it.inThisPass = 0 }

        /** False when this packet of the time [micros] was taken before. */
        fun add(micros: Long, bytes: Int): Boolean {
            if (newest != Long.MIN_VALUE && micros < newest - REACH_US) return false
            val count = recent.getOrPut(Mark(micros, bytes)) { Count() }
            if (++count.inThisPass <= count.taken) return false
            count.taken = count.inThisPass
            newest = maxOf(newest, micros)
            while (recent.keys.first().micros < newest - REACH_US) recent.remove(recent.keys.first())
            return true
        }

        private companion object {
            const val REACH_US = 10_000_000L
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

/** The length of the ADTS header that [packet] starts with, or 0 for a packet of AAC without one. */
internal fun adtsHeaderSize(packet: ByteArray): Int = when {
    packet.size < 7 || packet[0].toInt() and 0xFF != 0xFF || packet[1].toInt() and 0xF6 != 0xF0 -> 0
    // The last bit says that no checksum follows.
    packet[1].toInt() and 1 == 1 -> 7
    else -> 9
}

/** The AudioSpecificConfig that the ADTS header of [packet] amounts to, or null when it has none or names no channels. */
internal fun adtsConfig(packet: ByteArray): ByteArray? {
    if (adtsHeaderSize(packet) == 0) return null
    val third = packet[2].toInt() and 0xFF
    val type = (third shr 6) + 1
    val rate = third shr 2 and 0xF
    val channels = (third and 1 shl 2) or (packet[3].toInt() and 0xFF shr 6)
    if (channels == 0 || rate > 12) return null
    return byteArrayOf((type shl 3 or (rate shr 1)).toByte(), (rate and 1 shl 7 or (channels shl 3)).toByte())
}

/** The streams of a source as a file begins. See [SourceRecorder.start]. */
internal class RecordedStreams(val all: List<StreamInfo>, val known: Set<Int>, val picture: Int?)

/** How far behind the picture the sound of a stream may come, in microseconds. */
private const val LATE_SOUND_US = 3_000_000L

private const val NOTHING_RECORDED = "nothing was recorded: it ended before the first picture it could start on"

/** What a container says of itself, which is wrong in another one. */
private val TAGS_OF_THE_CONTAINER = setOf("major_brand", "minor_version", "compatible_brands", "encoder", "duration")

private val MATROSKA_SUBTITLES = setOf(
    "subrip", "text", "ass", "webvtt", "dvd_subtitle", "dvb_subtitle", "hdmv_pgs_subtitle", "hdmv_text_subtitle",
)

/**
 * Creates an empty file at [path], or throws what a recording that cannot start throws. A file already there stays as
 * it is.
 *
 * @return true when the file at [path] holds nothing, so that nothing is lost with it.
 */
internal expect fun createEmptyFile(path: String): Boolean

/** Deletes the file at [path], if it can. */
internal expect fun deleteFile(path: String)

/** Unsupported means this platform writes no files at all. Anything else is about [path]. */
private fun FFmpegException.asRecordingRefusal(path: String): RuntimeException = when (error) {
    is FFmpegError.Unsupported -> UnsupportedOperationException("this platform cannot write a recording: $message", this)
    else -> IllegalArgumentException("cannot create the recording at $path: $message", this)
}

private fun Throwable.describe(): String = message ?: this::class.simpleName ?: "unknown failure"
