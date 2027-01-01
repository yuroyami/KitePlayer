@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.DemuxOptions
import io.github.yuroyami.kiteffmpeg.FFmpegError
import io.github.yuroyami.kiteffmpeg.FFmpegException
import io.github.yuroyami.kiteffmpeg.MediaByteSource
import io.github.yuroyami.kiteffmpeg.MediaSource
import io.github.yuroyami.kiteffmpeg.open
import io.github.yuroyami.kiteffmpeg.OpenInterrupt
import io.github.yuroyami.kiteplayer.network.HlsTtml
import io.github.yuroyami.kiteplayer.network.dash.DashDoor
import io.github.yuroyami.kiteplayer.uri.FileUri
import io.github.yuroyami.kiteplayer.MediaContainer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.internal.WEB_PAGE_HEAD
import io.github.yuroyami.kiteplayer.internal.startsLikeMarkupList
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.StreamListFound
import io.github.yuroyami.kiteplayer.spi.FirstVariantChoice
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One opened item: the KiteFFmpeg source, and the lifetime of its readers when the item brought its
 * own reader. An interrupt must cancel that lifetime as well as stop the source, because FFmpeg's own
 * flag cannot end a read that waits inside the reader. [hls] is set for an HLS stream read through
 * the item's reader.
 */
internal data class OpenedItem(
    /** What the source reads: a blocking KiteFFmpeg source, or the async runtime's in the web worker (#568). */
    val input: SourceInput,
    /** The lifetime of every reader of the item, or null when the item brought no reader. */
    val readers: Job?,
    /**
     * The open's cancel request, which stays bound to the source until its close has finished,
     * so raising it later is safe at any moment, a close in flight included (#714).
     */
    val cancel: OpenInterrupt? = null,
    val hls: HlsLedger? = null,
    /** The variants of an HLS master playlist and the index of the one kept, for the track table. */
    val variants: List<io.github.yuroyami.kiteplayer.StreamVariant> = emptyList(),
    /** The cameras that [variants] show (#1592). */
    val angles: List<io.github.yuroyami.kiteplayer.CameraAngle> = emptyList(),
    val selectedVariant: Int? = null,
    /**
     * True when the URL fallback opened a scheme whose sender pushes media at the pace it plays, or
     * when a reader serves an item of one of [realTimeReaderSchemes].
     */
    val realTimeScheme: Boolean = false,
    /** True for a camera's pictures when nothing says that they are a whole file: no size of the reader, or no seek. */
    val endless: Boolean = false,
    /** The reader of a file still being written, which the source tells when to wait at its end (#430). */
    val growing: GrowingMediaIo? = null,
    /** The seek bar pictures an HLS stream names (#433). */
    val thumbnails: HlsThumbnails? = null,
    /** The time of day of an HLS stream's positions, from its playlists' dates (#444). */
    val times: HlsTimeOfDay? = null,
    /** Moves an HLS stream to another variant in place (#464). */
    val switch: HlsVariantSwitch? = null,
    /** Where a finished HLS playlist asks to start, in microseconds (#627), or null. */
    val suggestedStartUs: Long? = null,
    /** The protected part that follows what plays (#1522). */
    val protectedPart: () -> io.github.yuroyami.kiteplayer.spi.ProtectedPart? = { null },
    /** The stream runs the item's reader cuts its stream into (#706), or null. */
    val runs: io.github.yuroyami.kiteplayer.MediaIoRuns? = null,
    /** The window of a sliding live HLS playlist, or of live DASH through its stand-in (#677). */
    val window: HlsLiveWindow? = null,
    /** What the main playlist of an HLS stream carries for the app (#1590). */
    val sessionData: List<io.github.yuroyami.kiteplayer.HlsSessionData> = emptyList(),
    /** What the stream says of the closed captions inside its pictures (#1643). */
    val captionServices: List<io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo> = emptyList(),
    /** Which kind of file or stream it is, and how many bytes it has when something says so (#1776). */
    val container: MediaContainer? = null,
    val sizeBytes: Long? = null,
    /** The size of a file that arrives once and that the open saw a part of (#1800), or null for any other. */
    val arriving: (() -> Long?)? = null,
    /** The item's own reader, which opens the addresses that an HLS stream names, or null for any other item. */
    val related: MediaIo? = null,
    /** The tags that are not UTF-8 (#1822). */
    val rawTags: RawTags = RawTags(),
) {
    /** The blocking source, for the callers that read one: thumbnails, waveforms, loudness and the tests. */
    val source: MediaSource
        get() = input.blocking ?: error("this item was opened through the async runtime, which has no blocking source")
}

/**
 * Opens an item's reader as a KiteFFmpeg source the way the web worker needs: through the async
 * runtime, whose reads suspend (#568). [openItem] opens it blocking when it is given none.
 */
internal fun interface ReaderOpener {
    /**
     * Opens [io] with [options]. [hls] is set when [io] is an HLS playlist, and its related opener then
     * serves the addresses the playlist names. Every reader lives on [lifetime]. The opener owns [io]
     * from the call on and closes it when this throws, as the blocking open does.
     */
    suspend fun open(io: MediaIo, options: DemuxOptions, hls: HlsOpen?, lifetime: Job): SourceInput
}

/**
 * [reader], or when it reads a DASH manifest or an HLS playlist from a folder on disk, the reader that plays
 * it as the network transport plays the same one from a server (#1901). [reader] is closed when this fails.
 */
private suspend fun streamInFolder(reader: MediaIo, formatHint: String?, itemKeys: ItemKeys?): MediaIo {
    val path = reader.location?.let(FileUri::localPath)?.replace('\\', '/')?.lowercase() ?: return reader
    val hls = looksLikeHls(formatHint, reader.contentType, path)
    if (!hls && formatHint?.lowercase() != "dash" && !path.endsWith(".mpd") && !path.endsWith(".ism/manifest") && !path.endsWith(".isml/manifest")) return reader
    return try {
        val sniffed = SniffedMediaIo.sniff(reader, if (hls) MASTER_HEAD_BYTES else MANIFEST_HEAD_BYTES)
        val served = if (hls) HlsTtml.readerIfTtml(sniffed) { sniffed.head } else DashDoor.readerIfManifestInFolder(sniffed, { sniffed.head }, itemKeys)
        served ?: sniffed
    } catch (failure: Throwable) {
        reader.close()
        throw failure
    }
}

/** What finds the TTML subtitles of a master playlist, and the root element of a manifest. */
private const val MASTER_HEAD_BYTES = 512 * 1024 + 1
private const val MANIFEST_HEAD_BYTES = 4_096

/**
 * Opens a KiteFFmpeg source for [item]. Playback, thumbnails, waveforms and loudness all open
 * through here, so each gets the same options: [preOpenOptions] builds them from the typed fields
 * and the raw ones, and refuses a collision before any reader exists. The bytes come from the
 * item's own reader when it has one, then from a descriptor the item names when it can be read by
 * position, otherwise from the URL fallback: FFmpeg's own protocols on the URI. The caller closes
 * the source.
 *
 * Cancelling the calling coroutine ends the open, and this then throws a `CancellationException`
 * rather than a media error. The cancel raises an [OpenInterrupt], which FFmpeg sees inside its
 * network protocols and during stream discovery, and it interrupts the bridge of an item's own
 * reader. A wait anywhere else inside FFmpeg finishes before the cancel is seen.
 *
 * An item that is a list of streams throws [StreamListFound], with its reader closed (#1312).
 *
 * An HLS playlist read through the item's reader opens through [openHls]: the playlist is read
 * here, a master playlist keeps one variant, and the reader opens the addresses the playlist names.
 *
 * [readTimeout] is how long one network read of the URL fallback waits for bytes, unless the
 * item's `openOptions` set it. Null sets no timeout, so FFmpeg's own default applies.
 * [itemKeys] are the keys that open a protected stream. With [typesLostSegments], an HLS or DASH stream
 * whose segments could not be reached fails as `SourceUnavailable`, in place of FFmpeg's "invalid data".
 * Without [playsRuns], a file of several recordings (#1824) is read as FFmpeg reads it, as one.
 * Without [readsPackets], a file opens that its source cannot go back in to play.
 */
internal suspend fun openItem(
    item: MediaItem,
    readTimeout: Duration? = URL_FALLBACK_READ_TIMEOUT,
    readerOpener: ReaderOpener? = null,
    itemKeys: ItemKeys? = itemKeysOf(item.drm),
    typesLostSegments: Boolean = false,
    readsPackets: Boolean = true,
    firstVariant: FirstVariantChoice? = null,
    playsRuns: Boolean = true,
): OpenedItem {
    // Before anything native: a refused item never loads the codec library (#637).
    val asked = preOpenOptions(item)
    FFmpegLogForwarding.install()
    // Called once per open: the reader it makes belongs to this source and is closed with it.
    val opened = item.io?.open()?.let { streamInFolder(it, item.formatHint, itemKeys) } ?: if (playsRuns) joinedReader(item) else null
    val options = asked + cameraOptions(item, opened).filterKeys { it !in asked }
    // A reader that cuts its stream into runs is told the run to serve before its first read
    // (#706). Asked here, before any wrapper of the backend's own stands between.
    val runs = opened?.streamRuns
    item.demux.streamRun?.let { key ->
        val served = try {
            runs?.startAt(key)
        } catch (failure: Throwable) {
            opened?.close()
            throw failure
        }
        if (served == false) io.github.yuroyami.kiteplayer.KiteLog.log("KiteFFmpeg", "the stream no longer lists run $key, so it opens at its default run")
    }
    // A playlist that nothing marks is recognised by its first bytes (#400). The reader keeps them.
    val io = opened?.let { reader ->
        val address = reader.location ?: item.uri
        val marked = looksLikeHls(item.formatHint, reader.contentType, address) ||
            looksLikePls(item.formatHint, reader.contentType, address)
        if (marked || item.formatHint != null || !mayBeAPlaylist(reader.contentType) && !mayBeAMarkupList(reader.contentType, address)) {
            reader
        } else {
            try {
                SniffedMediaIo.sniff(reader, WEB_PAGE_HEAD)
            } catch (failure: Throwable) {
                reader.close()
                throw failure
            }
        }
    }
    // FFmpeg's fd protocol takes the "fd" key only with this exact URI.
    val descriptor = if (io == null && item.uri == "fd:") options["fd"]?.toIntOrNull()?.let(::descriptorByteSource) else null
    // It stays with the source the open returns, as MediaSource.interrupt() does.
    val cancel = OpenInterrupt()
    val rawTags = RawTags()
    // A list of stream addresses is not media: the streams it names are (#450). The player opens
    // those, each as an item of its own, so the open only says that this is a PLS file, or an M3U
    // list with no HLS tags (#1312).
    var playlistText: String? = null
    if (io != null) {
        val address = io.location ?: item.uri
        val pls = looksLikePls(item.formatHint, io.contentType, address) || (io is SniffedMediaIo && startsLikePls(io.head))
        val m3u = !pls && (looksLikeHls(item.formatHint, io.contentType, address) || (io is SniffedMediaIo && startsLikeHls(io.head)))
        val markup = io is SniffedMediaIo && startsLikeMarkupList(io.head)
        if (pls || m3u || markup) {
            val bytes = try {
                readPlaylist(io, item.uri)
            } catch (failure: Throwable) {
                io.close()
                throw failure
            }
            val text = bytes.decodeToString()
            streamListIn(bytes, text, pls, address)?.let { list ->
                io.close()
                throw StreamListFound(list, address)
            }
            if (markup) {
                io.close()
                throw PlaybackException(PlaybackError.NotMedia(address, "it is a playlist that this player cannot read"))
            }
            // An HLS playlist after all: its text is read, and the HLS path takes it as it is.
            playlistText = text
        }
    }
    return when {
        // The custom AVIO bridge: the reader carries the media, with no path and no FFmpeg protocol.
        io != null -> {
            // Every bridge of this source lives on it, the bridges of an HLS stream's segments too.
            val lifetime = sourceLifetime()
            val playlist = playlistText != null ||
                looksLikeHls(item.formatHint, io.contentType, io.location ?: item.uri) ||
                (io is SniffedMediaIo && startsLikeHls(io.head))
            val hls = if (playlist) {
                try {
                    openHls(item, io, lifetime, playlistText, readerCuts = runs != null, itemKeys = itemKeys, patience = readTimeout ?: Duration.INFINITE, firstVariant = firstVariant)
                } catch (failure: Throwable) {
                    io.close()
                    throw failure
                }
            } else {
                null
            }
            // A file still being written is read on past its end while the source reads packets (#430).
            val growing = if (hls == null) item.growth?.let { GrowingMediaIo(io, it.endsAfter) } else null
            val read = OpeningMediaIo(hls?.playlist ?: growing ?: io, item.uri, goesBack = readsPackets)
            val input = try {
                if (readerOpener != null) {
                    readerOpener.open(read, DemuxOptions(options = if (hls == null) options else options + hls.options(item), tagDecoder = rawTags), hls, lifetime)
                } else {
                    val bridge = BlockingMediaIo(read, lifetime)
                    val opened = openCancellably({ cancel.interrupt(); bridge.interrupt() }) {
                        if (hls == null) {
                            MediaSource.open(bridge, DemuxOptions(options = options, tagDecoder = rawTags), cancel)
                        } else {
                            MediaSource.open(
                                bridge,
                                options + hls.options(item),
                                cancel,
                                url = hls.url,
                                mimeType = HLS_MEDIA_TYPE,
                                nestedOpener = hls.opener(lifetime),
                            )
                        }
                    }
                    BlockingInput(opened)
                }
            } catch (failure: Throwable) {
                // A protected playlist the open met says so, in place of what FFmpeg made of it (#624).
                if (failure !is CancellationException) hls?.ledger?.refusal?.let { throw it }
                if (typesLostSegments && failure is FFmpegException && failure.error is FFmpegError.InvalidData && failure.asMissingKey(item) == null) {
                    hls?.ledger?.failureAtOpen(item.uri, failure)?.let { throw it }
                }
                if (failure is FFmpegException) read.refusal()?.let { throw it }
                if (failure is FFmpegException && failure.error is FFmpegError.InvalidData && read.isWebPage) throw webPageInPlaceOf(item.uri, io.contentType)
                // FFmpeg has only a number for what the reader said of the address.
                if (typesLostSegments && failure is FFmpegException && failure.error is FFmpegError.Io) hls?.ledger?.failureAtOpen(item.uri, failure)?.let { throw it }
                throw failure
            }
            hls?.ledger?.refusal?.let { refusal ->
                val _ = runCatching { input.close() }
                throw refusal
            }
            OpenedItem(
                input, lifetime, if (readerOpener != null) null else cancel, hls?.ledger, hls?.variants.orEmpty(), hls?.angles.orEmpty(), hls?.selectedVariant,
                growing = growing, thumbnails = hls?.thumbnails, times = hls?.times, switch = hls?.switch,
                suggestedStartUs = hls?.suggestedStartUs, protectedPart = hls?.protectedPart ?: { null }, runs = runs, window = hls?.window,
                sessionData = hls?.sessionData.orEmpty(), captionServices = hls?.captionServices ?: captionsOf(input, read.tsHead), related = if (hls == null) null else io,
                realTimeScheme = hls == null && fallbackScheme(item.uri) in realTimeReaderSchemes,
                endless = input.formatName == CAMERA_FORMAT && io.size == null,
                container = hls?.container ?: containerOf(input, read.head),
                rawTags = rawTags,
                sizeBytes = if (hls != null || item.growth != null || input.formatName in STREAM_FORMATS) null else (runs as? JoinedMediaIo)?.fileSize ?: io.size,
                arriving = if (hls == null && item.growth == null && io.isForwardOnlyFile && io.seekable) io::size else null,
            )
        }
        // No protocol reads the descriptor now, so no protocol is left to consume its key.
        descriptor != null -> {
            val head = headOf(descriptor)
            val input = BlockingInput(openCancellably(cancel::interrupt) { MediaSource.open(descriptor, DemuxOptions(options = options - "fd", tagDecoder = rawTags), cancel) })
            OpenedItem(input, null, cancel, rawTags = rawTags, container = containerOf(input, head), captionServices = captionsOf(input, head), sizeBytes = descriptor.size.takeIf { item.growth == null && input.formatName !in STREAM_FORMATS })
        }
        else -> {
            // Refused before anything is opened, so a scheme with no protocol sends nothing anywhere.
            requireFallbackScheme(item.uri)
            val guarded = keepingHeadersHome(item, options)
            val source = openCancellably(cancel::interrupt) { openUrlFallback(item.uri, item.formatHint, guarded, readTimeout, cancel, rawTags) }
            val input = BlockingInput(source)
            // FFmpeg read the file itself, so its size and its first bytes are looked up beside it.
            val file = if (source.formatName in STREAM_FORMATS) null else FileUri.localPath(item.uri)?.let(::localFileFacts)
            val facts = file.takeIf { item.growth == null }
            OpenedItem(input, null, cancel, rawTags = rawTags, container = containerOf(input, file?.head), captionServices = captionsOf(input, file?.head), sizeBytes = facts?.size, realTimeScheme = fallbackScheme(item.uri) in realTimeSchemes || source.formatName == "sdp", endless = source.formatName == CAMERA_FORMAT && !source.isSeekable)
        }
    }
}

/** The captions that the program maps in [head], the start of the bytes of [input], announce (#1643). */
private fun captionsOf(input: SourceInput, head: ByteArray?): List<io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo> =
    if (head == null || input.formatName != "mpegts") emptyList() else tsCaptionServices(head)

/** The first bytes of [file], which then stands at its start again. A file that cannot be read says so in its open. */
private fun headOf(file: MediaByteSource): ByteArray? = try {
    val head = ByteArray(FILE_HEAD_BYTES)
    val count = file.read(head, 0, head.size)
    file.seek(0)
    head.copyOf(count.coerceAtLeast(0))
} catch (_: Exception) {
    null
}

/**
 * What makes the open of a camera that sends JPEG pictures over HTTP end at its first picture (#1803).
 * Its content type names the format, so FFmpeg does not look at the bytes to find it, and it reads no
 * more pictures to guess a frame rate, which such pictures do not have. Pictures saved in a file, whose size
 * [reader] states, open as any film does.
 */
private fun cameraOptions(item: MediaItem, reader: MediaIo?): Map<String, String> {
    val sent = reader?.contentType?.substringBefore(';')?.trim().equals("multipart/x-mixed-replace", ignoreCase = true)
    val camera = if (item.formatHint == null) sent else item.formatHint == CAMERA_FORMAT
    // Asked last: a reader of stream runs starts its first one to answer it (#706).
    if (!camera || reader?.size != null) return emptyMap()
    return DemuxOptions(format = CAMERA_FORMAT).compile().toMap() + ("fpsprobesize" to "0")
}

/** FFmpeg's name for a row of JPEG pictures, each with a header of its own. */
internal const val CAMERA_FORMAT: String = "mpjpeg"

/**
 * Runs [open] and calls [interrupt] the moment the calling coroutine is cancelled. The open blocks
 * this thread inside FFmpeg, so the cancellation cannot arrive any other way. A cancelled open ends
 * as a cancellation, never as the media error FFmpeg reports for it.
 */
private suspend inline fun openCancellably(noinline interrupt: () -> Unit, open: () -> MediaSource): MediaSource {
    val source = try {
        interruptedWhenCancelled(interrupt, open)
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        throw failure
    }
    if (!currentCoroutineContext().isActive) {
        // FFmpeg finished with what it had read before the cancellation reached it.
        source.close()
        currentCoroutineContext().ensureActive()
    }
    return source
}

private suspend inline fun <T> interruptedWhenCancelled(noinline interrupt: () -> Unit, open: () -> T): T {
    val caller = currentCoroutineContext()[Job] ?: return open()
    // A child job completes as soon as its parent is cancelled, even while this thread is blocked
    // below, and its handler runs on the thread that cancelled. Completing it afterwards detaches
    // it, so the caller's job can finish.
    val link = Job(caller)
    link.invokeOnCompletion { cause -> if (cause != null) interrupt() }
    try {
        return open()
    } finally {
        link.complete()
    }
}

/**
 * Runs [open], one of the player's two doors into [openItem], and types what FFmpeg refused, which
 * the engine would otherwise report as `SourceUnavailable`, saying the bytes could not be reached.
 * The FFmpeg runtime rejection becomes `ConfigurationInvalid`, as [mappingFFmpegRuntimeRejection]
 * says. Invalid data becomes `NotMedia`: the bytes were reached and FFmpeg cannot read them as
 * media, as with a file that is not media, a damaged header, or an HLS playlist that breaks its
 * specification by using a variable it never defined (#452). The same bytes fail the same way every
 * time, so a retry is pointless, and FFmpeg's reason, which names what it refused, is the detail.
 * A key that [MediaItem.drm] lacks becomes `DrmKeyMissing`.
 * Thumbnails, waveforms and loudness keep FFmpeg's own exception, as their documentation says.
 */
internal inline fun <T> typingOpenFailures(item: MediaItem, open: () -> T): T = try {
    mappingFFmpegRuntimeRejection(open)
} catch (failure: FFmpegException) {
    failure.asMissingKey(item)?.let { throw it }
    if (failure.error !is FFmpegError.InvalidData) throw failure.asUnreachable(item.uri) ?: failure
    throw PlaybackException(PlaybackError.NotMedia(item.uri, failure.message))
}

/**
 * Runs [open] for [item], whose network reads wait [readTimeout], and reports an open that a quiet
 * sender failed as [PlaybackError.SourceStalled], with the timeout as how long it waited (#863).
 * Such an open fails once the timeout has passed: with FFmpeg's timeout error, with a generic
 * input error on udp and rtp, because udp's timeout gives that, or with "invalid data" on rtsp,
 * because FFmpeg's rtsp reader reports its own timeout that way. A failure that comes sooner is
 * not the timeout, so it stays as it is: a server that answers garbage at once is `NotMedia`.
 */
@OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
internal inline fun <T> stallingOpen(item: MediaItem, readTimeout: Duration?, open: () -> T): T {
    val waits = fallbackReadTimeout(item.uri, item.openOptions, readTimeout) ?: return open()
    val started = kotlin.time.TimeSource.Monotonic.markNow()
    try {
        return open()
    } catch (failure: FFmpegException) {
        val scheme = fallbackScheme(item.uri)
        val timedOut = failure.error is FFmpegError.TimedOut ||
            failure.error is FFmpegError.Io && scheme in datagramSchemes ||
            failure.error is FFmpegError.InvalidData && scheme == "rtsp"
        if (!timedOut || started.elapsedNow() < waits) throw failure
        throw PlaybackException(PlaybackError.SourceStalled(item.uri, waits))
    }
}

/** [openItem] for a caller that needs only the source, such as a test. It plays the first stream run of a stream cut into runs. */
internal suspend fun openSource(item: MediaItem): MediaSource = openItem(item).source

/**
 * Where one stream run of an item lies on the item's time, in microseconds, as [eachRun] reads it
 * (#706). A stream that lists no runs is one run at zero, of unknown length.
 */
internal class RunPlace(val atUs: Long, val lengthUs: Long?, val totalUs: Long?, val first: Boolean, val last: Boolean) {
    /** True when item time [us] is in this run. The first run takes what lies before it, and the last what lies after it. */
    fun holds(us: Long): Boolean = lengthUs == null || (first || us >= atUs) && (last || us < atUs + lengthUs)
}

/**
 * Calls [read] with each stream run of [item] in play order, for thumbnails, waveforms and
 * loudness (#706). Each run is an open of its own, closed after [read] returns. [wanted] decides
 * before an open whether a run is read at all. A live stream, and one that does not state the
 * length of each run, is read as one run, as the player plays it.
 */
internal suspend fun eachRun(
    item: MediaItem,
    wanted: (RunPlace) -> Boolean = { true },
    read: suspend (RunPlace, MediaSource) -> Unit,
) {
    val opened = try {
        openItem(item)
    } catch (found: StreamListFound) {
        throw PlaybackException(PlaybackError.NotMedia(item.label, found.message))
    }
    val listed = (opened.runs?.runs() ?: opened.switch?.runs())?.takeIf { !it.live }
    val lengths = listed?.runs?.map { run -> run.duration?.micros?.takeIf { it > 0L } }
    if (listed == null || lengths == null || null in lengths) {
        opened.source.use { source -> read(RunPlace(0L, null, null, first = true, last = true), source) }
        return
    }
    var held: MediaSource? = opened.source
    try {
        val totalUs = lengths.sumOf { it ?: 0L }
        var atUs = 0L
        for ((index, run) in listed.runs.withIndex()) {
            val lengthUs = lengths[index] ?: 0L
            val place = RunPlace(atUs, lengthUs, totalUs, first = index == 0, last = index == listed.runs.lastIndex)
            atUs += lengthUs
            // The first open plays the stream's default run, so that run needs no open of its own.
            val own = if (index == listed.playing) held.also { held = null } else null
            if (!wanted(place)) {
                own?.close()
                continue
            }
            val source = own ?: openItem(item.copy(demux = item.demux.copy(streamRun = run.key))).source
            source.use { read(place, it) }
        }
    } finally {
        held?.close()
    }
}

/**
 * The URL fallback: FFmpeg's own protocols read the URI, for an item with no reader and no
 * resolver answer. The build's protocols are those [fallbackSchemes] names, so https needs the
 * network module. Every network read waits at most [readTimeout], and FFmpeg limits the connection
 * itself to 5 seconds. The fallback does not reconnect. [cancel] stops the open while it waits on
 * the network.
 */
private fun openUrlFallback(
    uri: String,
    formatHint: String?,
    options: Map<String, String>,
    readTimeout: Duration?,
    cancel: OpenInterrupt,
    rawTags: RawTags,
): MediaSource =
    // Keys the demuxer did not consume come back from KiteFFmpeg instead of being dropped.
    MediaSource.open(
        fallbackAddress(uri, readTimeout),
        DemuxOptions(options = urlFallbackOptions(uri, options, formatHint, readTimeout), tagDecoder = rawTags),
        cancel,
    )

/**
 * The options the URL fallback opens [uri] with: [options], plus what bounds a read on its scheme
 * and what an SDP file needs, each only where the item does not set it in `MediaItem.openOptions`.
 * Every timeout is [readTimeout] in microseconds. A null [readTimeout] sets no timeout.
 *
 * - http, tcp and rtmp take `rw_timeout`, which limits each read and which FFmpeg copies to the tcp
 *   connection under them.
 * - udp takes its own `timeout`, which FFmpeg's udp protocol puts in place of `rw_timeout`.
 * - rtsp takes the demuxer's `timeout`, without which it waits for a camera for ever.
 * - An rtp address carries its timeout in the address instead, as [fallbackAddress] writes it, and
 *   an SDP file's session gives up after FFmpeg's own 10 seconds.
 * - An SDP file read from disk, by its `.sdp` name or [formatHint], may reach `udp` and `rtp`,
 *   because FFmpeg lets an input opened through `file` reach only `file`, `crypto` and `data`.
 */
internal fun urlFallbackOptions(
    uri: String,
    options: Map<String, String>,
    formatHint: String? = null,
    readTimeout: Duration? = URL_FALLBACK_READ_TIMEOUT,
): Map<String, String> {
    val timeout = readTimeout?.inWholeMicroseconds?.toString()
    var result = options
    when (fallbackScheme(uri)) {
        "http", "tcp", "rtmp" -> if (timeout != null && "rw_timeout" !in options) result = result + ("rw_timeout" to timeout)
        "udp", "rtsp" -> if (timeout != null && "timeout" !in options) result = result + ("timeout" to timeout)
        "file" -> {
            val sdp = formatHint.equals("sdp", ignoreCase = true) ||
                uri.substringBefore('?').endsWith(".sdp", ignoreCase = true)
            if (sdp && "protocol_whitelist" !in options) result = result + ("protocol_whitelist" to "file,udp,rtp")
        }
    }
    return result
}

/** How long one read of the URL fallback waits for bytes over the network, for an open with no stall timeout. */
internal val URL_FALLBACK_READ_TIMEOUT: Duration = 10.seconds

/** udp, whose read timeout ends a read with a generic input error, and rtp, which reads through udp. */
internal val datagramSchemes = setOf("udp", "rtp")

/**
 * The read timeout of the URL fallback for [uri] in a player whose stall timeout is [stall], or
 * null for an endless [stall] (#863). udp and rtp wait one second more: udp's timeout fails a
 * read with a generic input error, so the player's own stall watch must end the read first and
 * report it as stalled.
 */
internal fun stallReadTimeout(uri: String, stall: Duration): Duration? = when {
    stall.isInfinite() -> null
    fallbackScheme(uri) in datagramSchemes -> stall + 1.seconds
    else -> stall
}

/**
 * How long a read of [uri] waits with [options] before FFmpeg gives up on a quiet sender, as
 * [urlFallbackOptions] sets it from [readTimeout], or null for a scheme with no such timeout. A
 * stalled read reports at least this much silence (#863), because FFmpeg reads ahead and the
 * packets it had buffered keep arriving after the timeout fired.
 */
internal fun fallbackReadTimeout(uri: String, options: Map<String, String>, readTimeout: Duration? = URL_FALLBACK_READ_TIMEOUT): Duration? {
    val micros = when (fallbackScheme(uri)) {
        "http", "tcp", "rtmp" -> options["rw_timeout"]
        "udp", "rtsp" -> options["timeout"]
        // An rtp address carries its timeout itself, as fallbackAddress writes it.
        "rtp" -> uri.substringAfter('?', "").split('&').firstOrNull { it.startsWith("timeout=") }?.substringAfter('=')
        else -> return null
    }?.toLongOrNull() ?: return readTimeout
    return if (micros > 0) with(Duration) { micros.microseconds } else null
}

/**
 * The parent of every read, seek and nested open of one source. A supervisor, so one reader that
 * throws, as a segment's open over a failing network does, fails that call alone and the next
 * segment still opens (#718). With kotlinx.coroutines 1.11 a plain `Job` behaves the same, since a
 * `runBlocking` that throws hands the failure to its caller and not to its parent; the supervisor
 * keeps that true whatever the bridge runs, and `SourceLifetimeTest` holds it. The bridge's
 * interrupt still cancels it, and with it every call in flight.
 */
internal fun sourceLifetime(): Job = SupervisorJob()
