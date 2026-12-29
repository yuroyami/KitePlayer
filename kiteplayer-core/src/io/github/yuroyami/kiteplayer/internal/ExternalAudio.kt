package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioSource
import io.github.yuroyami.kiteplayer.KeyframeChoice
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.ReadState
import io.github.yuroyami.kiteplayer.spi.SubtitleDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException

/*
 * The audio files and streams an item plays beside its media (#392), which
 * [MediaItem.externalAudio] names. Each one is an input: a backend session of its own, opened
 * through the item's backend. The engine sees one session and one source. The source lists the
 * media's streams and the audio streams of every input, and reads them as one container would give
 * them, in the order of their timestamps. FFmpeg's HLS reader joins its audio renditions the same
 * way, and mpv plays an extra audio file through a reader of its own.
 */

/**
 * Where the stream indexes of external audio inputs start. A container numbers its streams from
 * zero, the ones it announces later included, so none reaches it, and the caption tracks the engine
 * makes start at 1 shl 24, above every input.
 */
internal const val EXTERNAL_AUDIO_STREAM_BASE: Int = 1 shl 20

/** How many stream indexes each input has. A stream of an input numbered past it is left out. */
internal const val EXTERNAL_AUDIO_STREAM_SPAN: Int = 1 shl 10

/** How many inputs fit below the caption tracks. An input past it is left out, with a warning. */
internal const val EXTERNAL_AUDIO_INPUT_LIMIT: Int =
    ((1 shl 24) - EXTERNAL_AUDIO_STREAM_BASE) / EXTERNAL_AUDIO_STREAM_SPAN

/** The index the engine knows stream [stream] of input [input] by, [input] counting from zero. */
internal fun externalAudioStreamIndex(input: Int, stream: Int): Int =
    EXTERNAL_AUDIO_STREAM_BASE + input * EXTERNAL_AUDIO_STREAM_SPAN + stream

/**
 * Opens [item] through [backend], and each of its external audio inputs beside it (#392). An item
 * with none opens exactly as [MediaBackend.open] opens it. Every open gets [context] (#1005).
 *
 * [resolve] gives the reader of one input, from the item made of it, or null to let the backend
 * open the address. The engine passes its network resolver. An input that cannot open, or holds no
 * audio track, is left out with [PlaybackWarning.AudioSourceUnreadable], which the session hands to
 * its warning sink. Only a failure of the media itself fails the open.
 *
 * An item that is a list of streams opens its first entry that opens (#1312), read as [lists] says.
 */
internal suspend fun openWithExternalAudio(
    backend: MediaBackend,
    item: MediaItem,
    context: OpenContext = OpenContext(),
    lists: StreamListRules = StreamListRules(item.io),
    resolve: suspend (MediaItem) -> MediaIo? = { null },
): BackendSession {
    val main = openStreamOrList(backend, item, context, lists, resolve)
    if (item.externalAudio.isEmpty()) return main
    val inputs = ArrayList<ExternalAudioInput>()
    val leftOut = ArrayList<PlaybackWarning>()
    try {
        item.externalAudio.forEachIndexed { number, declared ->
            if (number >= EXTERNAL_AUDIO_INPUT_LIMIT) {
                leftOut += PlaybackWarning.AudioSourceUnreadable(declared.uri, "an item plays at most $EXTERNAL_AUDIO_INPUT_LIMIT of them")
                return@forEachIndexed
            }
            try {
                inputs += openExternalAudio(backend, item, declared, context, resolve).inputAt(number)
            } catch (refused: ExternalAudioRefused) {
                leftOut += PlaybackWarning.AudioSourceUnreadable(declared.uri, refused.reason)
            }
        }
    } catch (failure: Throwable) {
        // A cancelled open leaves nothing open.
        inputs.forEach { val _ = runCatching { it.close() } }
        val _ = runCatching { main.close() }
        throw failure
    }
    return ExternalAudioSession(main, inputs, leftOut)
}

/** An audio file or stream opened to play beside an item, before it has its place among the item's others. */
internal class OpenedExternalAudio(private val declared: AudioSource, private val session: BackendSession, private val reader: MediaIo?) {
    /** This audio as input [number] of its item, which owns it from then on. */
    fun inputAt(number: Int): ExternalAudioInput = ExternalAudioInput(number, declared, session, reader)

    fun close() {
        try {
            session.close()
        } finally {
            val _ = reader?.let { runCatching { it.close() } }
        }
    }
}

/** Why an audio file or stream cannot play beside an item. */
internal class ExternalAudioRefused(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

/**
 * Opens [declared] to play beside [item], with its reader from [resolve].
 *
 * @throws ExternalAudioRefused when it cannot be opened or holds no audio track. Nothing stays open.
 */
internal suspend fun openExternalAudio(
    backend: MediaBackend,
    item: MediaItem,
    declared: AudioSource,
    context: OpenContext,
    resolve: suspend (MediaItem) -> MediaIo?,
): OpenedExternalAudio {
    // The item's headers go only to the item's own server, as for an external subtitle.
    val headers = if (sameHttpOrigin(declared.uri, item.uri)) item.headers else emptyMap()
    val asItem = MediaItem(uri = declared.uri, headers = headers, io = declared.io)
    var reader: MediaIo? = null
    val opened = try {
        reader = resolve(asItem)
        val owned = reader
        OpenedExternalAudio(declared, backend.open(if (owned == null) asItem else asItem.copy(io = MediaIoFactory { owned }), context.copy(itemKeys = null, firstVariant = null, playsRuns = false)), owned)
    } catch (failure: Throwable) {
        // The backend's own unwind may have closed the reader first. A second close is allowed.
        val _ = reader?.let { runCatching { it.close() } }
        if (failure is CancellationException) throw failure
        val detail = failure.message?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
        throw ExternalAudioRefused("it could not be opened$detail", failure)
    }
    if (opened.inputAt(0).streams.isEmpty()) {
        val _ = runCatching { opened.close() }
        throw ExternalAudioRefused("it holds no audio track")
    }
    return opened
}

/**
 * [session] with [input] added while it plays (#1297), for the demux lane alone, between two reads.
 * [reading] is what the source reads now, and [readToUs] is the latest time it gave, or null when it
 * gave none yet. The input is not read until one of its streams is selected, and [warn] hears of it.
 */
internal fun withInputAdded(
    session: BackendSession,
    input: ExternalAudioInput,
    reading: Set<Int>,
    readToUs: Long?,
    warn: (PlaybackWarning) -> Unit,
): BackendSession {
    input.session.setWarningSink(warn)
    if (session is ExternalAudioSession && session.join(input)) return session
    return ExternalAudioSession(session, listOf(input), emptyList()).also { it.takeOver(reading, readToUs, warn) }
}

/**
 * [listed], the stream list [packet] announces, with the external audio streams of this source
 * added when the packet came from the media itself, whose list does not know them (#392).
 */
internal fun PlayerMediaSource.streamsAnnouncedBy(packet: PlayerPacket, listed: List<PlayerStreamInfo>): List<PlayerStreamInfo> =
    if (this is ExternalAudioSource && packet !is ExternalAudioPacket) withExternalAudio(listed) else listed

/** One opened external audio input: its session, and its audio streams under the engine's indexes. */
internal class ExternalAudioInput(
    /** The input's place in [MediaItem.externalAudio], which its stream indexes are made of. */
    val number: Int,
    private val declared: AudioSource,
    val session: BackendSession,
    /** The reader the engine resolved for this input, or null when the backend opened the address. */
    private val reader: MediaIo? = null,
) {
    /** Closes the input, then the reader made for it. A reader takes a second close. */
    fun close() {
        try {
            session.close()
        } finally {
            val _ = reader?.let { runCatching { it.close() } }
        }
    }

    /** The address the item named for this input, for a warning about it. */
    val uri: String get() = declared.uri

    private val shift = atomic(0L)

    /**
     * What the input's times move by to be times of the media's open, in microseconds (#1019). The
     * input is timed on the item's timeline, and an open of one stream run counts from zero, so in a
     * stream run it is where the item's time starts in that open. Zero anywhere else.
     */
    var shiftUs: Long
        get() = shift.value
        set(value) {
            shift.value = value
        }

    private val base = externalAudioStreamIndex(number, 0)
    private val listed = atomic(relabel(session.source.streams))

    /** The input's audio streams as the engine lists them. Replaced whole, never changed in place. */
    val streams: List<PlayerStreamInfo> get() = listed.value

    /** True for an index of this input, listed or not. */
    fun owns(index: Int): Boolean = index >= base && index < base + EXTERNAL_AUDIO_STREAM_SPAN

    /** The index the input's own source knows [index] by. */
    fun ownIndex(index: Int): Int = index - base

    /** The engine's index of the input's own stream [index]. */
    fun engineIndex(index: Int): Int = base + index

    /** The stream at [index] as the input's own source describes it, which its decoders expect. */
    fun ownStream(index: Int): PlayerStreamInfo? =
        session.source.streams.firstOrNull { it.kind == TrackKind.Audio && it.index == ownIndex(index) }

    /** Takes in the input's stream list after a packet said it changed. */
    fun relist(own: List<PlayerStreamInfo>) {
        listed.value = relabel(own)
    }

    /** Only the sound: a picture, a cover or subtitles of an input are not the item's. */
    private fun relabel(own: List<PlayerStreamInfo>): List<PlayerStreamInfo> = own
        .filter { it.kind == TrackKind.Audio && it.index in 0 until EXTERNAL_AUDIO_STREAM_SPAN }
        .map { stream ->
            stream.copy(
                index = engineIndex(stream.index),
                title = declared.title ?: stream.title ?: redactUri(declared.uri).ifEmpty { null },
                language = declared.language ?: stream.language,
                // The media's own default sound stays the one an open chooses first.
                isDefault = false,
            )
        }
}

/**
 * The session of an item with external audio inputs: the media's session, with the audio streams
 * and decoders of each input added. Closing it closes every input and then the media.
 */
internal class ExternalAudioSession(
    private val main: BackendSession,
    opened: List<ExternalAudioInput>,
    leftOut: List<PlaybackWarning>,
) : BackendSession {
    /** Replaced whole when the demux lane adds one (#1297), and read by the decoders' lanes too. */
    private val held = atomic(opened)
    private val inputs: List<ExternalAudioInput> get() = held.value
    private val joined: ExternalAudioSource? = if (opened.isEmpty()) null else ExternalAudioSource(main.source, opened)

    /** Adds [input], and answers false when this session joins none, because every input was left out. */
    fun join(input: ExternalAudioInput): Boolean {
        val source = joined ?: return false
        held.value = inputs + input
        source.join(input)
        return true
    }

    /** The media was read alone until now, [reading] of it, up to [readToUs], and it has its sink already. */
    fun takeOver(reading: Set<Int>, readToUs: Long?, warn: (PlaybackWarning) -> Unit) {
        joined?.takeOver(reading, readToUs)
        joined?.warn = warn
    }

    /** The media's own source when every input was left out, so the item plays as if it named none. */
    override val source: PlayerMediaSource = joined ?: main.source

    override val videoDecoders: List<VideoDecoderFactory> get() = main.videoDecoders
    override val ownVideoDecodersReason: String? get() = main.ownVideoDecodersReason
    override val subtitleDecoders: List<SubtitleDecoderFactory> get() = main.subtitleDecoders

    /**
     * One factory for each place in the media's list and in the longest list of an input. For a
     * stream of the media it asks the media's factory at that place, and for a stream of an input,
     * that input's.
     */
    override val audioDecoders: List<AudioDecoderFactory>
        get() = if (inputs.isEmpty()) {
            main.audioDecoders
        } else {
            List(maxOf(main.audioDecoders.size, inputs.maxOf { it.session.audioDecoders.size })) { place -> Decoders(place) }
        }

    /** The warnings of the inputs left out, held until the engine gives its sink. */
    private val unsaid = atomic<List<PlaybackWarning>>(leftOut)

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        main.setWarningSink(sink)
        joined?.warn = sink
        inputs.forEach { it.session.setWarningSink(sink) }
        unsaid.getAndSet(emptyList()).forEach(sink)
    }

    override fun close() {
        var first: Throwable? = null
        fun attempt(close: () -> Unit) {
            try {
                close()
            } catch (failure: Throwable) {
                first?.addSuppressed(failure) ?: run { first = failure }
            }
        }
        attempt { joined?.close() }
        inputs.asReversed().forEach { input -> attempt { input.close() } }
        attempt { main.close() }
        first?.let { throw it }
    }

    private inner class Decoders(private val place: Int) : AudioDecoderFactory {
        override val name: String
            get() = main.audioDecoders.getOrNull(place)?.name
                ?: inputs.firstNotNullOfOrNull { it.session.audioDecoders.getOrNull(place)?.name }
                ?: "external audio"

        override suspend fun create(stream: PlayerStreamInfo): AudioDecoder? {
            val input = inputs.firstOrNull { it.owns(stream.index) }
                ?: return main.audioDecoders.getOrNull(place)?.create(stream)
            // The input's backend knows the stream by its own index and description.
            val own = input.ownStream(stream.index) ?: return null
            val decoder = input.session.audioDecoders.getOrNull(place)?.create(own) ?: return null
            return ExternalAudioDecoder(decoder, input)
        }
    }
}

/**
 * A decoder of an input's stream. It gives the backend its own packet back, which the backend may
 * downcast, and dates what it decodes in the media's open, by the input's [ExternalAudioInput.shiftUs].
 */
private class ExternalAudioDecoder(private val decoder: AudioDecoder, private val input: ExternalAudioInput) : AudioDecoder by decoder {
    override suspend fun send(packet: PlayerPacket?): Boolean =
        decoder.send(if (packet is ExternalAudioPacket) packet.own else packet)

    override suspend fun receive(): AudioBuffer? {
        val buffer = decoder.receive() ?: return null
        val shiftUs = input.shiftUs
        return if (shiftUs == 0L) buffer else ShiftedAudioBuffer(buffer, Pts(buffer.pts.micros + shiftUs))
    }
}

/** [buffer] dated at [pts]. */
private class ShiftedAudioBuffer(private val buffer: AudioBuffer, override val pts: Pts) : AudioBuffer by buffer

/** A packet of an input, under the engine's index of its stream, and dated in the media's open by [shiftUs]. */
internal class ExternalAudioPacket(
    val own: PlayerPacket,
    override val streamIndex: Int,
    /** The whole item's streams, when this packet changed the input's list. */
    override val newStreams: List<PlayerStreamInfo>?,
    private val shiftUs: Long = 0L,
) : PlayerPacket by own {
    override val pts: Pts? get() = own.pts?.let { if (shiftUs == 0L) it else Pts(it.micros + shiftUs) }
    override val dts: Pts? get() = own.dts?.let { if (shiftUs == 0L) it else Pts(it.micros + shiftUs) }

    /** The item's tags are the media's. */
    override val newContainerTags: Map<String, String>? get() = null

    /** The item's programmes are the media's. */
    override val newPrograms: List<io.github.yuroyami.kiteplayer.MediaProgram>? get() = null
}

/**
 * The source of an item with external audio inputs (#392): the media's source and each input's,
 * read as one. Every member not listed here answers for the media alone, as the item's length,
 * tags, chapters, attachments, variants, programmes, thumbnails and times of day do.
 *
 * The demux lane makes every call but [interrupt] and the read of [streams], as for any source.
 * The source cannot record: a recording is one file's packets, so [io.github.yuroyami.kiteplayer.spi.RecordingCapable]
 * is not passed on.
 */
internal class ExternalAudioSource(
    internal val main: PlayerMediaSource,
    opened: List<ExternalAudioInput>,
) : PlayerMediaSource by main {

    private val joined = atomic(opened)
    private val inputs: List<ExternalAudioInput> get() = joined.value

    /** One reader: the media's, or an input's. It is read only while one of its streams is selected. */
    private class Reader(val source: PlayerMediaSource, val input: ExternalAudioInput?) {
        /** The reader's own indexes of the streams it reads. */
        var selected: Set<Int> = emptySet()

        /** [readState] is asked from other threads. */
        @kotlin.concurrent.Volatile
        var reading = false

        /** The one packet read ahead, which the merge compares, and its time. */
        var ahead: PlayerPacket? = null
        var aheadAtUs = NO_TIME
        var ended = false

        /** True when the reader is not where the other readers are, so it seeks before its next read. */
        var misplaced = false

        /** True once an input's seek or read failed: it is read no more, and its sound ends (#803). */
        val gone = atomic(false)
        var lost: Boolean
            get() = gone.value
            set(value) {
                gone.value = value
            }

        /** True while the last selection asked for one of its streams, read or lost. */
        var asked = false

        fun dropAhead() {
            ahead?.close()
            ahead = null
            aheadAtUs = NO_TIME
        }
    }

    /** Replaced whole when an input is added, because [interrupt] and [isLost] are asked from other threads. */
    private val allReaders = atomic(listOf(Reader(main, null)) + opened.map { Reader(it.session.source, it) })
    private val readers: List<Reader> get() = allReaders.value

    /** Adds [input], which is not read until one of its streams is selected (#1297). Demux lane only. */
    fun join(input: ExternalAudioInput) {
        allReaders.value = readers + Reader(input.session.source, input)
        joined.value = inputs + input
    }

    /** The media was read alone until this source took it over: [reading] of it, up to [readToUs]. Demux lane only. */
    fun takeOver(reading: Set<Int>, readToUs: Long?) {
        val media = readers[0]
        media.selected = reading
        media.reading = reading.isNotEmpty()
        media.asked = media.reading
        frontierUs = readToUs ?: NO_TIME
    }

    /** Where a lost input is reported. The session sets it when the engine gives its sink. */
    var warn: (PlaybackWarning) -> Unit = {}

    /**
     * Runs [step] on [reader], and leaves an input out when it fails (#803). Inputs are optional at
     * the open, so they are at a seek and a read too: the input's sound ends with one warning, and
     * the media and every other input play on. A failure of the media's own reader is not caught.
     */
    private suspend fun tolerated(reader: Reader, what: String, step: suspend () -> Unit) {
        val input = reader.input
        if (input == null) {
            step()
            return
        }
        try {
            step()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // It was cut for a seek, which moves it, and it is not broken.
            if (reader.source.readState == ReadState.NeedsSeek) throw failure
            reader.lost = true
            reader.reading = false
            reader.dropAhead()
            readMediaAgain()
            warn(PlaybackWarning.AudioSourceUnreadable(input.uri, "$what failed: ${failure.message ?: failure::class.simpleName}"))
        }
    }

    /**
     * Reads the media again when nothing else is read (#1262). With the picture off, the sound of an
     * input is all that is read, and without it a read would find no reader, which is an end of the item.
     */
    private fun readMediaAgain() {
        if (readers.any { it.reading }) return
        val media = readers[0]
        if (media.selected.isEmpty()) {
            val all = main.streams.mapTo(HashSet()) { it.index }
            main.selectStreams(all)
            media.selected = all
        }
        media.reading = true
        media.ended = false
        media.misplaced = true
    }

    /** Whether the engine's stream [index] is of an input that failed. The engine asks from its own thread. */
    fun isLost(index: Int): Boolean = readers.any { it.lost && it.input?.streams?.any { stream -> stream.index == index } == true }

    /**
     * Seeks an input to [aim], a time of the media's open, which is the input's own time less its
     * shift. Answers where it landed, in the media's time, or null when it does not say.
     */
    private suspend fun seekInput(reader: Reader, aim: Pts): Pts? {
        var landed: Pts? = null
        tolerated(reader, "a seek") {
            val shiftUs = reader.input?.shiftUs ?: 0L
            landed = reader.source.seekToKeyframe(Pts((aim.micros - shiftUs).coerceAtLeast(0L)))?.let { Pts(it.micros + shiftUs) }
        }
        return landed
    }

    /** Where the inputs stop, in their own time, or null when they play to their end. */
    private var inputsUntilUs: Long? = null

    /**
     * Places the inputs on the item's timeline for an open of one stream run (#1019): the item's
     * time starts at [originUs] of the open, so each input's time moves by it, and the inputs stop
     * at [untilUs] of the item's time, where the run ends, or play to their end when it is null. An
     * input that was read is brought to where the reads are before its next read.
     */
    fun placeOnItem(originUs: Long, untilUs: Long?) {
        inputsUntilUs = untilUs
        for (reader in readers) {
            val input = reader.input ?: continue
            if (input.shiftUs == originUs) continue
            input.shiftUs = originUs
            reader.dropAhead()
            reader.ended = false
            if (reader.reading) reader.misplaced = true
        }
    }

    /** Where the reads are: the latest time handed out, or the place of the last seek. */
    private var frontierUs = NO_TIME

    /** The media's streams unchanged, then the audio streams of each input in the item's order. */
    override val streams: List<PlayerStreamInfo> get() = withExternalAudio(main.streams)

    fun withExternalAudio(listed: List<PlayerStreamInfo>): List<PlayerStreamInfo> = listed + inputs.flatMap { it.streams }

    /** True only when the media and every input can seek, because a seek moves them all. */
    override val seekable: Boolean get() = readers.all { it.source.seekable }

    /** Always true: each input is a download of its own, so the engine reads only the sound heard. */
    override val separateAudioRenditions: Boolean get() = true

    override fun leavesOut(from: Pts, until: Pts): Boolean = main.leavesOut(from, until)

    /**
     * Gives each reader its own part of [indices]. A reader with no stream in the set is not read
     * until it has one again, and its packet read ahead is dropped.
     */
    override fun selectStreams(indices: Set<Int>) {
        require(indices.isNotEmpty()) { "no stream was selected" }
        val wanted = readers.map { HashSet<Int>() }
        for (index in indices) {
            if (index < EXTERNAL_AUDIO_STREAM_BASE) {
                wanted[0] += index
                continue
            }
            val at = inputs.indexOfFirst { input -> input.streams.any { it.index == index } }
            require(at >= 0) { "stream $index is not one this source has" }
            wanted[at + 1] += inputs[at].ownIndex(index)
        }
        // The media first: its refusal of an index leaves every reader as it was.
        readers.forEachIndexed { at, reader ->
            val next = wanted[at]
            // A lost input that is chosen again is tried again (#1262).
            if (next.isNotEmpty() && !reader.asked) reader.lost = false
            reader.asked = next.isNotEmpty()
            if (next.isEmpty() || reader.lost) {
                reader.reading = false
                reader.dropAhead()
                return@forEachIndexed
            }
            if (next != reader.selected) {
                reader.source.selectStreams(next)
                reader.selected = next
            }
            if (!reader.reading) {
                reader.reading = true
                reader.ended = false
                reader.misplaced = true
            }
        }
        readMediaAgain()
    }

    /** Asks every reader, since the lane may wait inside any one. False when one of them cannot. */
    override fun interrupt(): Boolean {
        var all = true
        readers.forEach { if (!it.source.interrupt()) all = false }
        return all
    }

    /** A cut is for every reader, so each of them has to read on after it. */
    override val recoversFromCancel: Boolean get() = readers.all { it.lost || it.source.recoversFromCancel }

    /** Cuts every reader, since the lane may wait inside any one. */
    override fun cancelRead() = readers.forEach { if (!it.lost) it.source.cancelRead() }

    /** One that is not read stays cut until it is chosen again, and then it seeks before its first read. */
    override val readState: ReadState
        get() = when {
            main.readState == ReadState.Stopped -> ReadState.Stopped
            readers.any { it.reading && it.source.readState == ReadState.NeedsSeek } -> ReadState.NeedsSeek
            else -> ReadState.Ready
        }

    /**
     * The packet with the lowest decode time among the readers that are read, one packet read
     * ahead for each. A packet with no time goes out at once. A reader at its end gives nothing
     * more, and the answer is null once every reader read is at its end. A read of the media that
     * fails fails as any source's read does; an input whose read or seek fails is left out with
     * [PlaybackWarning.AudioSourceUnreadable], and its sound ends (#803).
     */
    override suspend fun readPacket(): PlayerPacket? {
        var next: Reader? = null
        val mediaRead = readers[0].reading
        for (reader in readers) {
            if (!reader.reading) continue
            if (reader.misplaced) align(reader)
            if (reader.ahead == null && !reader.ended) tolerated(reader, "a read") { fill(reader) }
            if (!reader.reading) continue
            if (reader.ahead == null) continue
            if (reader.aheadAtUs == NO_TIME) {
                next = reader
                break
            }
            if (next == null || reader.aheadAtUs < next.aheadAtUs) next = reader
        }
        // The last input read was lost just now, and the media is read in its place (#1262).
        if (next == null && !mediaRead && readers[0].reading) return readPacket()
        if (next == null) {
            // A later read asks each reader again, as it would ask one source at its end again.
            readers.forEach { it.ended = false }
            return null
        }
        val packet = next.ahead
        if (next.aheadAtUs != NO_TIME && next.aheadAtUs > frontierUs) frontierUs = next.aheadAtUs
        next.ahead = null
        next.aheadAtUs = NO_TIME
        return packet
    }

    private suspend fun fill(reader: Reader) {
        val packet = reader.source.readPacket()
        if (packet == null) {
            reader.ended = true
            return
        }
        val input = reader.input
        val ownAtUs = (packet.dts ?: packet.pts)?.micros
        val untilUs = inputsUntilUs
        if (input != null && untilUs != null && ownAtUs != null && ownAtUs >= untilUs + PAST_END_US) {
            // Past the end of the stream run this open plays: the run after it plays the rest (#1019).
            // The feeder cuts the sound at the end itself, so a little more is read than is heard.
            packet.close()
            reader.ended = true
            return
        }
        val shiftUs = input?.shiftUs ?: 0L
        reader.aheadAtUs = ownAtUs?.let { it + shiftUs } ?: NO_TIME
        reader.ahead = if (input == null) {
            packet
        } else {
            val merged = packet.newStreams?.let { own ->
                input.relist(own)
                streams
            }
            ExternalAudioPacket(packet, input.engineIndex(packet.streamIndex), merged, shiftUs)
        }
    }

    /** Brings a reader that was not read, or that a failed seek left behind, to where the reads are. */
    private suspend fun align(reader: Reader) {
        reader.misplaced = false
        // Nothing was read and nothing sought, so every reader is at its start, which for an input
        // placed on a later stream run's open is not where the open starts (#1019).
        val shiftUs = reader.input?.shiftUs ?: 0L
        if (frontierUs == NO_TIME && shiftUs == 0L || !reader.source.seekable) return
        reader.dropAhead()
        reader.ended = false
        // The decoder needs the sound before the start to settle, and the feeder drops it.
        val runUpUs = reader.input?.streams?.maxOfOrNull { soundRunUpUs(it) } ?: 0L
        seekInput(reader, Pts(if (frontierUs == NO_TIME) -runUpUs else frontierUs))
    }

    /** Seeks every reader read, as [seekToKeyframe] with a choice does, and answers the media's landing. */
    override suspend fun seekToKeyframe(target: Pts): Pts? = seek(target, null)

    /** The files are read each at its own place, and the sound heard need not be the media's. */
    override suspend fun seekToSound(target: Pts): Boolean = false

    /**
     * Seeks the media by [choice], then each input read to the keyframe before the place the media
     * landed. When the media does not say where it landed, that place is the time of its next
     * packet, read ahead here, and [target] when it has none. The packets read ahead before the
     * seek are dropped. The answer is the media's own, so the engine finds an unknown landing from
     * the first decoded frame as it always does.
     */
    override suspend fun seekToKeyframe(target: Pts, choice: KeyframeChoice): Pts? = seek(target, choice)

    private suspend fun seek(target: Pts, choice: KeyframeChoice?): Pts? {
        val read = readers.filter { it.reading }
        val first = read.firstOrNull() ?: error("selectStreams must be called before seeking")
        // A seek that fails part way leaves the rest marked, and the next read brings them along.
        read.forEach { reader ->
            reader.dropAhead()
            reader.ended = false
            reader.misplaced = true
        }
        frontierUs = target.micros
        if (first.input != null) {
            // Only an input is read, so its failure is that input's and not the item's (#1262).
            val landed = seekInput(first, target)
            if (!first.lost) first.misplaced = false
            return landed ?: target
        }
        val landing = if (choice == null) first.source.seekToKeyframe(target) else first.source.seekToKeyframe(target, choice)
        first.misplaced = false
        if (read.size == 1) return landing
        var aim = landing
        if (aim == null) {
            fill(first)
            aim = if (first.aheadAtUs == NO_TIME) target else Pts(first.aheadAtUs)
        }
        frontierUs = aim.micros
        for (reader in read) {
            if (reader === first) continue
            seekInput(reader, aim)
            reader.misplaced = false
        }
        return landing
    }

    /** Drops the packets read ahead. The session closes the media's source and each input's. */
    override fun close() {
        readers.forEach { it.dropAhead() }
    }

    private companion object {
        const val NO_TIME = Long.MIN_VALUE
        const val PAST_END_US = 100_000L
    }
}
