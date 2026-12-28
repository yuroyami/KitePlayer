package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.MediaItem

/**
 * Everything needed to read and decode one media item, from one place.
 *
 * A backend is asked to open a media item and answers with a [BackendSession]: the packet cursor plus
 * the decoder factories that go with it. The engine never assembles those pieces itself, and that is
 * the whole point of this interface: a backend brings all of it, so an application can replace it.
 *
 * Nothing is discovered. Kotlin/Native has no classpath service lookup, so there is no such thing as
 * "the platform default found on the classpath": whoever creates the player passes a backend in, or
 * the pipeline cannot be built and says so.
 */
public interface MediaBackend {
    /**
     * Opens [media] and returns the session that reads and decodes it.
     *
     * Called on the engine's demux worker, so the implementation may block on I/O the way libavformat
     * does. Throwing is how a backend refuses: the engine turns the failure into a typed
     * [io.github.yuroyami.kiteplayer.PlaybackError].
     *
     * [MediaItem.io] is a factory and must be invoked at most ONCE per call to this member. The
     * engine has already resolved and wrapped whatever the application supplied, so what the
     * factory answers with is this session's reader: close it with the session, and never keep it
     * past one.
     */
    public suspend fun open(media: MediaItem): BackendSession

    /**
     * Opens [media] with the player's settings in [context] (#1005). The engine calls only this
     * form. The default ignores [context] and calls the form above.
     *
     * A backend that opens network addresses itself overrides this. With [OpenContext.proxy] set,
     * it sends its requests through the proxy, or refuses the item with
     * [io.github.yuroyami.kiteplayer.PlaybackError.ConfigurationInvalid]. It never connects past
     * the proxy.
     */
    public suspend fun open(media: MediaItem, context: OpenContext): BackendSession = open(media)

    /**
     * One line for the diagnostics dump: the backend's name and whatever configuration it
     * carries that a bug report would want. The default is the class name; a backend that takes
     * options overrides this to echo them, which is how its option pairs, as configured, reach
     * the dump without the engine knowing any backend's shape.
     */
    public fun describeForDiagnostics(): String = this::class.simpleName ?: "backend"

    /**
     * The version and the build of the media library behind this backend, for a support bundle, or
     * null when it has none to tell (#1131). It may load that library, and the engine takes a throw
     * for null.
     */
    public val version: String? get() = null

    /**
     * The parser for external subtitle FILES, or null when this backend brings none.
     *
     * The engine owns reading the file and timing the cues; the parsing lives above the core
     * (the `kiteplayer-subtitles` module cannot be a core dependency, because it already depends
     * on the core for the cue model), so the backend supplies it exactly like it supplies
     * decoders. With null, external subtitle entries warn typed and are skipped.
     */
    public fun subtitleFileParser(): SubtitleFileParser? = null

    /**
     * Whether this device decodes the picture codec [codec] in hardware for a picture of [width] x [height], or null when the
     * backend cannot tell, as here (#1695). [codec] is a name as a playlist writes it, such as `hvc1.1.6.L93.B0`, and the size
     * is null when the stream does not state it. The engine asks while an item opens, and keeps the answers.
     */
    public suspend fun decodesInHardware(codec: String, width: Int?, height: Int?): Boolean? = null
}

/** Parses one subtitle file's whole text into timed cues. See [MediaBackend.subtitleFileParser]. */
public fun interface SubtitleFileParser {
    /** [vttHint] is true when the file names or opens itself as WebVTT; SubRip otherwise. */
    public fun parse(text: String, vttHint: Boolean): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>

    /**
     * Reads a subtitle file's bytes as [encoding], or answers null when this parser has no table
     * for it.
     *
     * The engine decides the encoding from the bytes, and asks only for the multi-byte East Asian
     * ones: `Shift_JIS`, `EUC-JP`, `GBK`, `Big5` and `EUC-KR`, as the WHATWG Encoding Standard
     * names them. It may ask for all five for one file. It sets aside a reading with more than a
     * little U+FFFD in it and weighs the rest by how likely their characters are, so a byte sequence
     * the table cannot read must become U+FFFD. With the default null, such a file is read as
     * single-byte text and the engine warns. An exception counts as null.
     */
    public fun decode(bytes: ByteArray, encoding: String): String? = null

    /**
     * Reads a file whose text [parse] found no cues in (#492): one in a format this parser's own
     * readers do not know, such as SAMI, MicroDVD, SubViewer, or a Blu-ray or DVD image track.
     *
     * [bytes] are the file as it was read, [text] the engine's reading of them as text, in the
     * encoding it decided, and [uri] the address the file came from, so a reader that needs the file
     * beside it, as a VobSub index needs its `.sub`, can open that. Null, the default, when this
     * parser cannot read the file either, and the engine then refuses it, naming the format its name
     * suggests.
     */
    public suspend fun parseOther(bytes: ByteArray, text: String, uri: String): SubtitleFileReading? = null

    /**
     * As the other [parseOther], for a format that is two files (#1269). [readBeside] reads the whole
     * file at an address through the reader of the item, wherever that is, and answers null when
     * there is none. A VobSub index asks it for its `.sub` file. The engine calls this one, and the
     * default hands the file on without [readBeside]. A parser that wraps another one by delegation and
     * overrides one of the two overrides both.
     */
    public suspend fun parseOther(
        bytes: ByteArray,
        text: String,
        uri: String,
        readBeside: suspend (uri: String) -> ByteArray?,
    ): SubtitleFileReading? = parseOther(bytes, text, uri)
}

/** What [SubtitleFileParser.parseOther] read from a subtitle file. */
public class SubtitleFileReading(
    /** The cues, sorted by start time. */
    public val cues: List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>,
    /**
     * The format's short name, as FFmpeg names its reader: `sami`, `microdvd`, `vobsub`. The track's
     * codec is `external/` and this name.
     */
    public val format: String,
    /**
     * The frame rate the cue times were counted at by assumption, because the file counts frames
     * and does not say how fast they come, as a MicroDVD file without its frame-rate line does; null
     * for a file whose times are times. The engine moves such cues onto the video's own frame rate.
     */
    public val assumedFrameRate: Double? = null,
)

/**
 * One opened media item: the cursor over its packets, and the decoders that can consume them.
 *
 * The factory lists are ordered best first and may be empty, which is how a backend says it cannot
 * decode a kind of stream at all. The engine tries them in order for each selected stream and
 * deselects a stream whose every candidate refuses.
 *
 * Closing the session closes the source and everything the backend opened with it. Decoders the engine
 * created from the factories are the engine's to close, and it closes them before this.
 */
public interface BackendSession : AutoCloseable {
    /** The packet cursor over the opened item. */
    public val source: PlayerMediaSource
    /** Video decoder factories, best first. Empty when this backend decodes no video. */
    public val videoDecoders: List<VideoDecoderFactory>
    /** Audio decoder factories, best first. Empty when this backend decodes no audio. */
    public val audioDecoders: List<AudioDecoderFactory>

    /**
     * Factories for the subtitle formats this backend can decode over the packet path. The engine
     * asks the first factory that accepts the selected subtitle stream; an empty list means
     * subtitle tracks cannot be selected on this backend.
     */
    public val subtitleDecoders: List<SubtitleDecoderFactory>

    /**
     * Why the video must decode on this session's own [videoDecoders] and not on a renderer's own
     * decoder, or null when either may (#609). A backend names a decoder setting here that only its
     * own decoders apply, as the FFmpeg backend does for its decoder options and low-delay
     * decoding. The engine then skips the renderer's decoders with a
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.HardwareDecodeUnavailable] warning. The
     * session's own decoders may still decode in hardware.
     */
    public val ownVideoDecodersReason: String? get() = null

    /**
     * Where the engine installs its warning reporter after open, so backend degradations (a
     * hardware-to-software fallback, colour approximation) surface as
     * [io.github.yuroyami.kiteplayer.PlayerEvent.Warning] instead of dying in a backend-private
     * default. A backend with nothing to report keeps the empty default; a backend that already has
     * an application-level listener calls both.
     */
    public fun setWarningSink(sink: (io.github.yuroyami.kiteplayer.PlaybackWarning) -> Unit) {}
}
