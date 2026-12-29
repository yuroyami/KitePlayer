// This module IS the one that speaks FFmpeg, so the raw-syntax opt-in belongs here: the annotation
// exists to name that coupling, not to forbid it. MediaItem.videoFilter is an FFmpeg filter chain
// and only this backend can act on one.
@file:OptIn(KiteFFmpegLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DecoderTuning
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.FirstVariantChoice
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.SubtitleDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.dsl.DemuxOptions
import kotlin.time.Duration

/**
 * The FFmpeg backend, as one session-shaped object.
 *
 * This is what the engine is handed on a target where KiteFFmpeg exists. It opens the container and
 * returns the cursor over it together with the decoder factories that belong to that cursor, so nothing
 * above it ever has to know that the source and the decoders are the same implementation underneath.
 * The engine used to reach these factories by downcasting the source, which is the defect this removes.
 *
 * @param onWarning where decoder degradations go. Colour approximation and a permitted hardware-to-
 *        software fallback are both reported here. The callback runs on the decoder's own worker, so
 *        it must be cheap and must not block. The default discards.
 */
public class KiteFFmpegMediaBackend(
    private val onWarning: (PlaybackWarning) -> Unit = {},
    /**
     * Decoder configuration as `av_opt_set` strings, applied to every video decoder this backend
     * opens, with `PlayerConfig.decoderTuning` over them, which is where a `PlaybackProfile` goes. A
     * wrong key fails the decoder open with the funnel's own typed error. A renderer's own decoder
     * does not take them, so a stream decodes on this backend's decoders while any are set.
     */
    private val decoderOptions: Map<String, String> = emptyMap(),
    /** Open video decoders in low-delay shape for every player, whatever its `PlayerConfig.decoderTuning` says. */
    private val lowDelayDecode: Boolean = false,
) : MediaBackend {

    /** How an item's own reader is opened: blocking when null, through the async runtime in the web worker (#568). */
    internal var readerOpener: ReaderOpener? = null

    private val refusedHardware = RefusedHardware()

    /** FFmpeg's version and where its build came from. */
    override val version: String
        get() = io.github.yuroyami.kiteffmpeg.FFmpeg.identity.let { "FFmpeg ${it.runtimeVersionInfo} (${it.provisioning}, ${it.buildLicenseFlavour})" }

    /** The option pairs exactly as configured, printed by the diagnostics dump. */
    override fun describeForDiagnostics(): String =
        "KiteFFmpegMediaBackend(decoderOptions=$decoderOptions, lowDelayDecode=$lowDelayDecode, asyncReads=${readerOpener != null})"

    /**
     * External subtitle files, ASS, TTML and LRC lyrics included: the pure parsers this module ships,
     * and FFmpeg's own readers for every other format (#492). East Asian files are read with the tables
     * of kiteplayer-subtitles, the same on every target.
     */
    override fun subtitleFileParser(): io.github.yuroyami.kiteplayer.spi.SubtitleFileParser =
        object : io.github.yuroyami.kiteplayer.spi.SubtitleFileParser {
            override fun parse(text: String, vttHint: Boolean): List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue> =
                io.github.yuroyami.kiteplayer.subtitle.SubtitleText.parse(text, vttHint)

            override fun decode(bytes: ByteArray, encoding: String): String? =
                io.github.yuroyami.kiteplayer.subtitle.EastAsianText.decode(bytes, encoding)

            // Every other format is FFmpeg's to read (#492).
            override suspend fun parseOther(bytes: ByteArray, text: String, uri: String) =
                parseOther(bytes, text, uri) { null }

            override suspend fun parseOther(
                bytes: ByteArray,
                text: String,
                uri: String,
                readBeside: suspend (uri: String) -> ByteArray?,
            ) = io.github.yuroyami.kiteplayer.subtitle.SubtitleText.parseBytes(bytes) ?: SubtitleFiles.read(bytes, text, uri, readBeside)
        }

    /**
     * Opens [media] as [open] does. With [OpenContext.proxy] set, an `http` item that FFmpeg reads
     * itself goes through the proxy (#703). Any other item that FFmpeg would read over its own
     * network protocols fails with [PlaybackError.ConfigurationInvalid] before anything connects
     * (#1005). With a SOCKS proxy it is the other way round: `rtmp`, `rtsp` with its media over TCP, and `tcp` go through it, and
     * a plain `http` item without a reader fails (#1577). An item with a reader, a local file and a descriptor still open.
     *
     * An item that FFmpeg reads over its own network protocols waits [OpenContext.stallTimeout]
     * for a quiet sender, in place of the 10 seconds of [open] (#863). udp and rtp wait one second
     * more, so the player's stall watch ends their read first. [Duration.INFINITE] sets no
     * timeout, and FFmpeg's own default applies. A timeout in `MediaItem.openOptions` still wins.
     * An open that such a timeout ends fails with [PlaybackError.SourceStalled].
     *
     * Video decoders open with [OpenContext.decoderTuning] over this backend's own settings (#1266).
     */
    override suspend fun open(media: MediaItem, context: OpenContext): BackendSession {
        val proxy = context.proxy
        val timeout = stallReadTimeout(media.uri, context.stallTimeout)
        val keys = context.itemKeys ?: itemKeysOf(media.drm)
        if (proxy != null && proxy.isSocks && media.io == null && fallbackScheme(media.uri) in socksSchemes) {
            return openThroughRelay(media, proxy) { relay, relayed ->
                open(media, timeout, context.decoderTuning, keys, context.readsPackets, context.firstVariant, relayed, relay, context.playsRuns)
            }
        }
        val item = proxy?.let { throughProxy(media, it) } ?: media
        return open(item, timeout, context.decoderTuning, keys, context.readsPackets, context.firstVariant, playsRuns = context.playsRuns)
    }

    /** Runs [open] with [media] as FFmpeg reaches it through the SOCKS [proxy], and the relay that carries it (#1577). */
    private suspend fun openThroughRelay(media: MediaItem, proxy: NetworkProxy, open: suspend (ProxyRelay, MediaItem) -> BackendSession): BackendSession {
        fun refuse(detail: String): Nothing = throw PlaybackException(PlaybackError.ConfigurationInvalid(detail))
        socksRefusal(media)?.let { refuse(it) }
        val server = streamServer(media.uri) ?: refuse("a SOCKS proxy needs the host and the port of a stream")
        val relay = try {
            openProxyRelay(server, proxy)
        } catch (failure: Exception) {
            refuse(failure.message ?: "the player cannot listen on this device")
        } ?: refuse("this platform cannot carry ${server.scheme} through a SOCKS proxy")
        try {
            return open(relay, throughRelay(media, server, relay))
        } catch (failure: Throwable) {
            val why = relay.failure
            relay.close()
            // FFmpeg only saw its connection end.
            if (why == null || failure is kotlinx.coroutines.CancellationException) throw failure
            throw PlaybackException(PlaybackError.SourceUnavailable(media.uri, failure, why, io.github.yuroyami.kiteplayer.SourceFailureReason.NoAnswer))
        }
    }

    /** [decodesInHardware] of this device (#1695). */
    override suspend fun decodesInHardware(codec: String, width: Int?, height: Int?): Boolean? =
        io.github.yuroyami.kiteplayer.ffmpeg.decodesInHardware(codec, width, height)

    override suspend fun open(media: MediaItem): BackendSession = open(media, URL_FALLBACK_READ_TIMEOUT, DecoderTuning(), itemKeysOf(media.drm))

    @OptIn(KitePlayerLowLevelApi::class)
    private suspend fun open(
        media: MediaItem, readTimeout: Duration?, tuning: DecoderTuning, itemKeys: ItemKeys?,
        readsPackets: Boolean = true, firstVariant: FirstVariantChoice? = null, reached: MediaItem = media, relay: ProxyRelay? = null,
        playsRuns: Boolean = true,
    ): BackendSession {
        // MediaSource.open is where KiteFFmpeg's FFmpeg identity gate runs, before its first allocation.
        // A rejection there is not about this file and never will be: it means the linked FFmpeg does not
        // match the headers KiteFFmpeg was compiled against, so every open fails and retrying is pointless.
        // Mapping it here is what stops the engine from reporting it as SourceUnavailable, which would
        // say the bytes could not be reached. See FFmpegRuntimeCheck.kt. Media FFmpeg cannot read
        // becomes NotMedia there too, with FFmpeg's reason.
        val source = typingOpenFailures(media) {
            stallingOpen(media, readTimeout) { openItem(reached, readTimeout, readerOpener, itemKeys, typesLostSegments = true, readsPackets, firstVariant, playsRuns)
                    // A file beside the item is another stream.
                    .toSource(media.demux.tagEncoding, if (playsRuns) io.github.yuroyami.kiteplayer.spi.currentLiveMemory() else null) }
        }
        source.relay = relay
        // What the open itself warned of reaches both listeners, the engine's too, which comes later (#1828).
        val early = ArrayList<PlaybackWarning>()
        source.onWarning = { early += it }
        source.attachItemFilters(media, readTimeout)
        // The option echo's honest half: a key the demuxer never consumed did nothing,
        // and the caller hears that once, typed, instead of discovering it by measurement.
        // The keys of a file that turned out not to be protected are no mistake of the caller.
        val unused = if (media.hasKeys) source.unusedOpenOptions - DECRYPTION_KEYS else source.unusedOpenOptions
        if (unused.isNotEmpty()) early += PlaybackWarning.OptionsUnused(unused)
        source.onWarning = onWarning
        early.forEach(onWarning)
        source.videoDecoderOptions = decoderOptions + tuning.options
        source.videoLowDelay = lowDelayDecode || tuning.lowDelayDecode || source.showsOnArrival
        source.refusedHardware = refusedHardware.begin(media)
        return KiteFFmpegBackendSession(source, early)
    }
}

/**
 * One opened container and its decoders.
 *
 * The lists come from the source itself, because a KiteFFmpeg decoder is opened against the very
 * container context the packets are read from. The first subtitle factory decodes the TEXT formats
 * (SubRip, WebVTT, and ASS at the dialogue tier) over the packet path with no C involved. The
 * second decodes the image formats (Blu-ray, DVB, DVD and XSUB) through FFmpeg's own decoders.
 * A stream both refuse is deselected by the engine rather than failing the open.
 */
private class KiteFFmpegBackendSession(
    private val kiteCodec: KiteFFmpegSource,
    /** The warnings from before the engine's sink was set. */
    private var early: List<PlaybackWarning>,
) : BackendSession {

    override val source: PlayerMediaSource get() = kiteCodec

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        // The engine's reporter joins whatever listener the application installed at construction,
        // so a hardware fallback is never silent again and an app listener keeps
        // seeing what it saw before.
        val existing = kiteCodec.onWarning
        kiteCodec.onWarning = { warning ->
            existing(warning)
            sink(warning)
        }
        early.forEach(sink)
        early = emptyList()
    }

    override val videoDecoders: List<VideoDecoderFactory> = kiteCodec.videoDecoderFactories()

    /** The decoder options and low-delay decoding reach only this backend's decoders, not a renderer's (#609). */
    override val ownVideoDecodersReason: String?
        get() = when {
            kiteCodec.videoDecoderOptions.isNotEmpty() ->
                "the backend's decoder options (${kiteCodec.videoDecoderOptions.keys.joinToString()}) apply only to its own decoders"
            kiteCodec.videoLowDelay -> "low-delay decoding applies only to the backend's own decoders"
            else -> null
        }

    override val audioDecoders: List<AudioDecoderFactory> = kiteCodec.audioDecoderFactories()

    override val subtitleDecoders: List<SubtitleDecoderFactory> =
        listOf(
            KiteFFmpegSubtitleDecoderFactory(),
            KiteFFmpegImageSubtitleDecoderFactory(kiteCodec),
            KiteFFmpegCaptionDecoderFactory(kiteCodec),
            // The CEA-708 services beside CC1 (#678), which FFmpeg's caption decoder skips.
            io.github.yuroyami.kiteplayer.subtitle.Cea708DecoderFactory(),
        )

    override fun close(): Unit = kiteCodec.close()
}

/**
 * The item's typed fields respelled as the pre-open options they are, followed by the raw
 * [MediaItem.openOptions]. `headers` is the http protocol's own option, one CRLF-joined block
 * exactly as the protocol documents it. `formatHint` is KiteFFmpeg's forced input format, so the
 * open uses that demuxer without probing. [MediaItem.demux] becomes the keys that
 * [toFFmpegOptions] lists. The keys of [MediaItem.drm] become the MP4 reader's own list of keys. On
 * media an option cannot apply to (headers on a local file), the open path's unused-option warning
 * says so, typed, except for the keys.
 *
 * A raw key that a typed field also sets is refused, naming both. Letting either side win would
 * quietly undo a setting the caller made on purpose.
 *
 * Internal rather than private for exactly one reason: its unit test, which needs no FFmpeg.
 *
 * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] for such a collision.
 */
internal fun preOpenOptions(media: MediaItem): Map<String, String> {
    // Each typed option with the name of the item field that sets it.
    val typed = LinkedHashMap<String, Pair<String, String>>()
    if (media.headers.isNotEmpty()) {
        // The block is joined by line breaks, so one inside a key or a value would add a request
        // header the application never meant to send (#867).
        for ((key, value) in media.headers) {
            if (key.any { it == '\r' || it == '\n' } || value.any { it == '\r' || it == '\n' }) {
                throw PlaybackException(
                    PlaybackError.ConfigurationInvalid(
                        "MediaItem.headers holds a line break in the header \"${key.filterNot { it == '\r' || it == '\n' }}\". " +
                            "A header name or value cannot hold CR or LF.",
                    ),
                )
            }
        }
        val block = media.headers.entries.joinToString(separator = "") { (key, value) -> "$key: $value\r\n" }
        typed["headers"] = block to "headers"
    }
    // KiteFFmpeg spells a forced demuxer as one option pair of its own; the open does not probe.
    media.formatHint?.let { hint ->
        for ((key, value) in DemuxOptions(format = hint).compile()) typed[key] = value to "formatHint"
    }
    for ((key, value) in media.demux.toFFmpegOptions()) typed[key] = value to "demux"
    if (media.hasKeys) {
        // FFmpeg compares the ids as text, in lower case and without dashes.
        val keys = media.drm?.keys.orEmpty().entries.joinToString(":") { (id, key) ->
            "${id.replace("-", "").lowercase()}=${key.lowercase()}"
        }
        typed[DECRYPTION_KEYS] = keys to "drm"
    }

    for (key in media.openOptions.keys) {
        val field = typed[key]?.second ?: continue
        throw PlaybackException(
            PlaybackError.ConfigurationInvalid(
                "MediaItem.openOptions sets \"$key\", and MediaItem.$field sets it too. Set it in one place only.",
            ),
        )
    }
    // The keys of a stream go to the readers of its segments, in the same option of that list.
    if (media.hasKeys && media.openOptions[SEGMENT_OPTIONS]?.contains(DECRYPTION_KEYS) == true) {
        throw PlaybackException(
            PlaybackError.ConfigurationInvalid(
                "MediaItem.openOptions sets \"$DECRYPTION_KEYS\" in \"$SEGMENT_OPTIONS\", and MediaItem.drm sets it too. Set it in one place only.",
            ),
        )
    }
    return typed.mapValues { it.value.first } + media.openOptions
}
