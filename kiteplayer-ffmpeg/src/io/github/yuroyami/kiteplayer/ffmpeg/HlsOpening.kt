// The HLS path reads MediaItem.openOptions, FFmpeg's own option names, to leave a key the caller set alone.
@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.internal.WEB_PAGE_HEAD
import io.github.yuroyami.kiteplayer.internal.isWebPage
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.github.yuroyami.kiteffmpeg.MediaByteOpener
import io.github.yuroyami.kiteffmpeg.MediaByteSource
import io.github.yuroyami.kiteplayer.MediaContainer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.network.dash.readId3Boxes
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.StreamVariant
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import io.github.yuroyami.kiteplayer.network.hlsSteering
import io.github.yuroyami.kiteplayer.network.hlsClosedCaptions
import io.github.yuroyami.kiteplayer.network.hlsSessionData
import io.github.yuroyami.kiteplayer.network.streamKindOf
import io.github.yuroyami.kiteplayer.HlsSessionData
import io.github.yuroyami.kiteplayer.network.refusesProtection
import io.github.yuroyami.kiteplayer.network.DownloadedMedia
import io.github.yuroyami.kiteplayer.network.ContentSteering
import io.github.yuroyami.kiteplayer.network.HlsLowLatencyPlaylist
import io.github.yuroyami.kiteplayer.network.HlsVariables
import io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist
import io.github.yuroyami.kiteplayer.network.StreamKeys
import io.github.yuroyami.kiteplayer.network.asStreamVariant
import io.github.yuroyami.kiteplayer.network.chooseHlsVariant
import io.github.yuroyami.kiteplayer.network.hlsDrmRefusal
import io.github.yuroyami.kiteplayer.network.hlsSuggestedStartUs
import io.github.yuroyami.kiteplayer.network.hlsCameraAngles
import io.github.yuroyami.kiteplayer.network.keepOneHlsVariant
import io.github.yuroyami.kiteplayer.network.withHlsAngles
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.playableHlsVariants
import io.github.yuroyami.kiteplayer.spi.FirstVariantChoice
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.spi.ProtectedPart
import io.github.yuroyami.kiteplayer.spi.itemKeysOf
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import io.github.yuroyami.kiteplayer.network.HlsInit
import io.github.yuroyami.kiteplayer.network.HlsMaster
import io.github.yuroyami.kiteplayer.network.HlsVariant
import io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay

/**
 * How an HLS item opens through its reader.
 *
 * The playlist is read here, whole, and a master playlist keeps one variant (see
 * [keepOneHlsVariant]). FFmpeg then reads the playlist from memory, with the reader's address as
 * the base of the playlist's relative addresses. When the reader can open related addresses, the
 * opener hands FFmpeg a new reader for each variant playlist, segment and key, on the same
 * lifetime as the playlist's bridge, so one interrupt reaches every read.
 */
internal class HlsOpen(
    /** The playlist as FFmpeg reads it. Closing it closes the item's reader. */
    val playlist: MediaIo,
    /** The address the playlist's relative addresses resolve against. */
    val url: String,
    /**
     * Opens each address the playlist names, at a byte offset and for a length when FFmpeg asks for a
     * range, or null where this build of FFmpeg takes no opener and its own protocols read them.
     * The blocking [opener] and the web worker's async opener both call it (#568).
     */
    val related: (suspend (url: String, offset: Long, length: Long?) -> MediaIo?)?,
    val ledger: HlsLedger,
    /** Every variant of a master playlist, in playlist order, or empty for a media playlist. */
    val variants: List<StreamVariant> = emptyList(),
    /** The index of the variant that plays, or null for a media playlist. */
    val selectedVariant: Int? = null,
    /** The cameras that [variants] show, or empty for one (#1592). */
    val angles: List<io.github.yuroyami.kiteplayer.CameraAngle> = emptyList(),
    /** The seek bar pictures of a master playlist that names an image stream, or null (#433). */
    val thumbnails: HlsThumbnails? = null,
    /** The time of day of the stream's positions, from its playlists' dates (#444). */
    val times: HlsTimeOfDay = HlsTimeOfDay(),
    /** Moves a master playlist's stream to another variant in place, or null when it cannot (#464). */
    val switch: HlsVariantSwitch? = null,
    /** Where the playlist asks to start, once FFmpeg has read the playlist that says (#627). */
    val start: HlsStart = HlsStart(null, null, null),
    /** The window of a sliding live playlist, from the playlists FFmpeg reads (#677). */
    val window: HlsLiveWindow = HlsLiveWindow(),
    /**
     * FFmpeg's `live_start_index` for an open that
     * [io.github.yuroyami.kiteplayer.DemuxPolicy.liveStart] puts behind the live
     * edge (#677), or null for the stream's own start.
     */
    val liveStartIndex: Int? = null,
    /** The keys of a protected stream, which FFmpeg's reader of its fMP4 segments takes (#1514), or null. */
    val keys: StreamKeys? = null,
    /** The protected part that follows what plays, once a playlist said so (#1522). */
    val protectedPart: () -> ProtectedPart? = { null },
    /** What the main playlist carries for the app (#1590). */
    val sessionData: List<HlsSessionData> = emptyList(),
    /** What the main playlist says of the closed captions inside the picture (#1643). */
    val captionServices: List<io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo> = emptyList(),
    /** What the playlist stands for: HLS itself, DASH or Smooth Streaming (#1776). */
    val container: MediaContainer = MediaContainer.Hls,
) {
    /** Where a finished media playlist asks to start, in microseconds (#627), or null. */
    val suggestedStartUs: Long? get() = start.startUs

    /** [related] for FFmpeg's blocking reads, each reader bridged on [lifetime], or null. */
    fun opener(lifetime: Job): MediaByteOpener? {
        val related = related ?: return null
        return object : MediaByteOpener {
            override fun open(url: String): MediaByteSource? =
                ledger.request(lifetime) { related(url, 0L, null)?.let { BlockingMediaIo(it, lifetime) } }

            // FFmpeg's byte range segment, so its first request asks for the range only (#871).
            override fun open(url: String, offset: Long, length: Long?): MediaByteSource? =
                ledger.request(lifetime) { related(url, offset, length)?.let { BlockingMediaIo(it, lifetime) } }
        }
    }

    /**
     * The pre-open options this open adds. A segment address often has no file extension, so
     * FFmpeg's extension check must not refuse it; the opener decides which addresses open. A live
     * playlist that names a start point with `EXT-X-START` starts there, as RFC 8216 asks, rather
     * than three segments from its end, which FFmpeg does only with `prefer_x_start` on (#627). A
     * segment that is no media, such as a session description, opens no address of its own, because
     * only `data` stays open to FFmpeg beside the opener. A key the caller set stays as the caller set it.
     */
    fun options(item: MediaItem): Map<String, String> = buildMap {
        if (related != null && "extension_picky" !in item.openOptions) put("extension_picky", "0")
        if (related != null && "protocol_whitelist" !in item.openOptions) put("protocol_whitelist", "data")
        val index = liveStartIndex
        if (index != null && "live_start_index" !in item.openOptions) {
            // The open starts where the engine asked, not where the playlist asks (#677).
            put("live_start_index", index.toString())
            if ("prefer_x_start" !in item.openOptions) put("prefer_x_start", "0")
        } else if ("prefer_x_start" !in item.openOptions) {
            put("prefer_x_start", "1")
        }
        val held = this@HlsOpen.keys?.listed.orEmpty()
        if (held.isNotEmpty()) {
            // The option is a list of options, whose own value here is a list of keys.
            val list = held.entries.joinToString("\\:") { (id, key) -> "$id\\=$key" }
            put(SEGMENT_OPTIONS, listOfNotNull(item.openOptions[SEGMENT_OPTIONS]?.takeIf { it.isNotEmpty() }, "$DECRYPTION_KEYS=$list").joinToString(":"))
        }
    }
}

/** The option of FFmpeg's HLS reader that hands options to the readers of its segments. */
internal const val SEGMENT_OPTIONS: String = "seg_format_options"

/** The most bytes a playlist may have. A day of two second segments is about 3 MB. */
internal const val MAX_PLAYLIST_BYTES: Int = 16 * 1024 * 1024

/**
 * Reads [io]'s playlist and prepares the open. [lifetime] is the lifetime of every bridge of the
 * source. A live playlist that goes missing is asked for again for nearly [patience] (#1892). The caller closes [io] when this throws.
 */
internal suspend fun openHls(
    item: MediaItem,
    reader: MediaIo,
    lifetime: Job,
    read: String? = null,
    readerCuts: Boolean = false,
    itemKeys: ItemKeys? = itemKeysOf(item.drm),
    patience: Duration = URL_FALLBACK_READ_TIMEOUT,
    firstVariant: FirstVariantChoice? = null,
): HlsOpen {
    // Every address of the stream opens through it, which takes the protection the keys open off its playlists.
    // What is asked for ahead goes through it too, so nothing behind a protected part is asked for.
    // The list of a DASH stream is written by the player, and its numbers only rise.
    val continuity = if (readerCuts || !nestedOpensSupported) null else HlsContinuity()
    val io = HlsProtectedReader(continuity?.let { HlsContinuingReader(reader, it) } ?: reader, item.uri, itemKeys?.let { StreamKeys(it, item.uri) })
    val ahead = HlsOpensAhead(lifetime, joinsRanges = readerCuts) { address, offset, length ->
        if (offset == 0L && length == null) io.openRelated(address) else io.openRelated(address, offset, length)
    }
    return try {
        openHls(item, io, lifetime, ahead, read, readerCuts, downloaded = (reader as? DownloadedMedia)?.isDownloaded == true, patience, continuity, FirstVariant(item, firstVariant))
    } catch (failure: Throwable) {
        ahead.close()
        throw failure
    }
}

/** Keeps the variant that a stream starts on: the one [item] names, or the one the app's rule [asks] for (#1579), or our own choice. */
private class FirstVariant(private val item: MediaItem, private val asks: FirstVariantChoice?) {
    /** What the app's rule answered. A later one stands in for one that cannot play, for a missing key or sound. */
    private val answers = ArrayList<Int>()

    /** The codec of the last answer, which was chosen for this device (#1695). */
    @kotlin.concurrent.Volatile
    private var codec: String? = null

    /** [chosen], or the best variant with the same picture in the codec that the open took. */
    fun inItsCodec(chosen: HlsVariant, offered: List<HlsVariant>): HlsVariant = codec?.let { codec ->
        offered.filter { it.videoCodec == codec && it.size == chosen.size && it.hdr == chosen.hdr }.maxByOrNull { it.bandwidth }
    } ?: chosen

    suspend fun keep(master: String, refused: Set<Int>): HlsMaster? {
        if (asks == null || item.demux.variant != null) return kept(master, refused, item.demux.variant)
        answers.firstOrNull { it !in refused }?.let { return kept(master, refused, it) }
        val own = kept(master, refused, null) ?: return null
        val known = playableHlsVariants(own.variants)
        val angle = own.variants[own.chosen].angle
        val there = own.variants.withIndex().filter { (index, variant) -> index !in refused && index in known && variant.angle == angle }
        if (own.variants.size < 2 || there.isEmpty()) return own
        val plays = there.filter { (_, variant) -> variant.codecs.all(::hlsCodecDecodable) }.ifEmpty { there }
        val answer = asks.choose(plays.map { (index, variant) -> variant.asStreamVariant(index) }, own.chosen)
        answers += answer
        codec = own.variants.getOrNull(answer)?.videoCodec
        return if (answer == own.chosen) own else kept(master, refused, answer)
    }

    private fun kept(master: String, refused: Set<Int>, wanted: Int?): HlsMaster? =
        keepOneHlsVariant(master, item.demux.maxBitrate, item.demux.maxVideoHeight, wanted, item.demux.fit, ::hlsCodecDecodable, refused)
}

/** [openHls], with every address of the stream opened through [ahead]. */
private suspend fun openHls(
    item: MediaItem,
    io: HlsProtectedReader,
    lifetime: Job,
    ahead: HlsOpensAhead,
    read: String?,
    readerCuts: Boolean,
    downloaded: Boolean,
    patience: Duration,
    continuity: HlsContinuity?,
    first: FirstVariant,
): HlsOpen {
    val base = io.location ?: item.uri
    val whole = withHlsAngles(read ?: readPlaylist(io, item.uri).decodeToString())
    // FFmpeg takes any text by its content, and its readers of scripts open addresses past the item's reader.
    if (!whole.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
        // A network that asks for a login answers with its own page.
        if (isWebPage(whole.encodeToByteArray())) throw webPageInPlaceOf(item.uri, io.contentType)
        throw PlaybackException(PlaybackError.NotMedia(item.uri, "the HLS playlist does not start with #EXTM3U"))
    }
    // FFmpeg asks for a media playlist with no master again at the same address.
    val _ = continuity?.read(base, whole)
    // Without an opener FFmpeg reads the stream's playlists itself, so a protected one stops here (#624).
    if (!nestedOpensSupported) hlsDrmRefusal(whole, item.uri)?.let { throw it }
    // A steered stream offers the qualities of one network, and the others stand in for it (#1426).
    val steered = hlsSteering(whole)
    // The variables of a stream and its networks decide its addresses, so those are read when FFmpeg asks.
    val readsAhead = steered == null && "#EXT-X-DEFINE:" !in whole
    val offer = io.offer(steered?.master ?: whole, base, readsAhead, first::keep)
    continuity?.renditions = renditionsOf(offer.text, base).keys
    // An item that asks for a later stream run, or for a place behind the live edge, opens elsewhere, and
    // a steered stream opens on the network its service names.
    val asksAhead = opensAheadSupported && steered == null && item.demux.streamRun == null && item.demux.liveStart == null
    if (asksAhead && offer.master != null) {
        ahead.playlists(playlistsOf(offer.master, offer.text, base))
        askAhead(offer.master, base, ahead)
    }
    // The first header of a playlist opens the stream, unless the item asks for a later part of it.
    val checksHeaders = nestedOpensSupported && readsAhead && (readerCuts || item.demux.streamRun == null)
    val sounds = if (offer.master == null || !checksHeaders) {
        SoundsThere(offer.master, offer.text, offer.refused)
    } else {
        val backups = HlsFailover(offer.master.backups, base)
        soundsThere(offer.master, offer.text, offer.refused, mayChange = item.demux.variant == null, base, { address -> lostTrack(address, ahead, backups) }, first::keep)
    }
    val master = sounds.master
    val text = if (master == null) io.accept(sounds.text, base) else sounds.text
    // The player gives up on a read that brings nothing for all of it, and the answer of the server says more.
    val ledger = HlsLedger(item.uri, renditionsOf(offer.text, base), patience = patience * 0.9)
    continuity?.onRestart = ledger::restarted
    for ((address, detail) in sounds.lost) ledger.failed(address, detail)
    for ((index, detail) in sounds.passedOver) ledger.variantFailed(index, detail)
    // The kept variant's backups stand in for it when an address fails (#440).
    var steering: ContentSteering? = null
    val failover = HlsFailover(steered?.backups ?: master?.backups.orEmpty(), base) { steering?.touch() }
    // What was downloaded came from one network, so nothing is asked for it.
    if (steered != null && io.location != null && !downloaded) {
        val opened = TimeSource.Monotonic.markNow()
        steering = ContentSteering(
            address = Playlists.resolve(base, steered.server),
            prefix = "_HLS_",
            pathway = failover::pathway,
            bitsPerSecond = io::networkBitsPerSecond,
            open = { address -> io.openRelated(address) },
            steer = failover::steer,
            elapsedMicros = { opened.elapsedNow().inWholeMicroseconds },
            lifetime = lifetime,
        ).also { it.start() }
    }
    if (asksAhead) {
        if (master == null) {
            ahead.playlists(mapOf(base to HlsOpensAhead.Kind.Variant))
            ahead.keep(text, base, HlsOpensAhead.Kind.Variant, base)
            ahead.read(text, base)
        } else {
            ahead.playlists(playlistsOf(master, text, base))
        }
        ledger.ahead = ahead
    }
    val times = HlsTimeOfDay()
    val window = HlsLiveWindow()
    // A reader with no location of its own is asked too: the item's address stands in for it (#1211).
    val nested = nestedOpensSupported
    // A stream with one variant, and a media playlist with no master, is served by a switch too, so
    // a map in another codec starts a stream run of its own there as well (#1017). A reader that
    // cuts its stream into runs itself, as the DASH stand-in does, is read as it is, and so is one
    // whose playlist defines variables, which only FFmpeg puts in, some from the playlist's own address.
    val alone = nested && !readerCuts && "#EXT-X-DEFINE:" !in text && (master == null || master.variants.size == 1)
    // No related reader sees this playlist (#1828).
    if (master == null && namesAKey(text)) ledger.encrypted = true
    // FFmpeg reloads a media playlist from its own address, which is the base it reads it under.
    if (master == null && !alone) {
        times.read(base, text)
        window.read(base, text)
    }
    // With two variants or more, the kept one is served by a switch that can move to another (#464),
    // and so is each audio rendition that changes with the variant (#859). The switch also cuts the
    // stream into stream runs where its codec changes, and serves the run the item asks for (#621).
    var lowLatency: HlsLowLatencyReads? = null
    val switch = if (master != null && nested && (master.variants.size > 1 || alone)) {
        // A sound that every variant shares goes through the switch too: where the switch moves the times of a part, as it does
        // for an advertisement in fragmented MP4, the sound has to move with the picture. A protected one is read with the key
        // of its first map, so a later map is written for that one.
        val renditions = hlsAudioRenditions(text, master.variants, master.chosen, base, shared = true)
        val passed = passedRenditions(master.playlist, base, renditions)
        // A low-latency playlist is given to FFmpeg one segment per part (#458).
        val reads = HlsLowLatencyReads(
            playlists = master.addresses.mapTo(HashSet()) { Playlists.resolve(base, it) } +
                renditions.flatMap { it.addresses.filterNotNull() } + passed,
            upstream = { address -> if (failover.isEmpty) ahead.open(address) else failover.open(address) { ahead.open(it) } },
            lifetime = lifetime,
            window = window,
        )
        lowLatency = reads
        HlsVariantSwitch(
            addresses = master.addresses.map { Playlists.resolve(base, it) },
            traits = master.variants,
            initial = master.chosen,
            choose = {
                val offered = master.variants.filterIndexed { at, variant -> at !in sounds.refused && variant.angle == master.variants[master.chosen].angle }
                val best = chooseHlsVariant(offered, item.demux.maxBitrate, item.demux.maxVideoHeight, item.demux.fit, ::hlsCodecDecodable)
                master.variants.indexOf(first.inItsCodec(best, offered))
            },
            openAddress = reads::open,
            openAddressAt = { address, offset, length ->
                if (offset == 0L && length == null) {
                    reads.open(address)
                } else if (failover.isEmpty) {
                    ahead.open(address, offset, length)
                } else {
                    failover.open(address) { ahead.open(it, offset, length) }
                }
            },
            // The next byte delivered clears the ledger's count, so the stream still ends clean.
            leftOut = ledger::failed,
            checkHeader = if (!checksHeaders) null else { header -> checkHeader(header, ahead, failover) },
            variantLeftOut = { index, _, detail -> ledger.variantFailed(index, detail) },
            renditions = renditions,
            streamRun = item.demux.streamRun,
            passThrough = passed,
            apart = ledger::apart,
            mayStepDownAtOpen = item.demux.variant == null,
            refused = sounds.refused,
            keys = io.keys,
        )
    } else if (master == null && alone) {
        // The media playlist is the one variant, and FFmpeg reads it at the switch's address
        // through a master of one line. The plan takes the text read here rather than ask again.
        val reads = HlsLowLatencyReads(setOf(base), { address -> ahead.open(address) }, lifetime, window)
        lowLatency = reads
        val first = reads.accept(base, text.encodeToByteArray(), base)
        HlsVariantSwitch(
            addresses = listOf(base),
            traits = emptyList(),
            initial = 0,
            choose = { 0 },
            openAddress = reads::open,
            openAddressAt = { address, offset, length ->
                if (offset == 0L && length == null) reads.open(address) else ahead.open(address, offset, length)
            },
            leftOut = ledger::failed,
            streamRun = item.demux.streamRun,
            apart = ledger::apart,
            read = mapOf(base to (first to base)),
            keys = io.keys,
        )
    } else {
        null
    }
    val playlist = when {
        master == null && switch != null -> "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n${HlsVariantSwitch.PLAYLIST}\n"
        master == null -> text
        switch != null -> switch.served(master.servedFrom(HlsVariantSwitch.PLAYLIST))
        else -> master.playlist
    }.let { if (master == null) it else withoutStartTag(it) }
    // A master names its start in the kept variant's playlist, or in itself, and FFmpeg reads that
    // playlist through the opener during its own open, which is where the start is read (#627).
    val start = when {
        // The run served names its own start, which the served playlist keeps only from the stream's first segment.
        master == null && switch != null -> HlsStart(HlsVariantSwitch.PLAYLIST, null, null)
        master == null -> HlsStart(null, null, hlsSuggestedStartUs(text))
        switch != null -> HlsStart(HlsVariantSwitch.PLAYLIST, text, null)
        nested -> HlsStart(keptVariantAddress(master.playlist)?.let { Playlists.resolve(base, it) }, text, null)
        else -> HlsStart(null, null, null)
    }
    val reads = lowLatency
    val related: (suspend (String, Long, Long?) -> MediaIo?)? = if (nested) {
        { url, offset, length -> openRelatedIo(io, ahead, url, offset, length, ledger, failover, times, switch, reads, start, window) }
    } else {
        // No segment open will say where FFmpeg starts, which for a playlist that has ended is its first.
        times.anchorAtStart(base)
        null
    }
    val known = playableHlsVariants(master?.variants.orEmpty())
    val variants = master?.variants.orEmpty().mapIndexedNotNull { index, variant ->
        // A variant that no key opens is not offered (#1514), nor one with a layout nothing here knows (#1709).
        if (index in offer.refused || index !in known) return@mapIndexedNotNull null
        variant.asStreamVariant(index)
    }
    // An open behind the live edge counts its segments in the media playlist that plays (#677):
    // the text read here, or the kept variant's playlist, read once more for it.
    val liveStartIndex = item.demux.liveStart?.let { behind ->
        val mediaText = when {
            master == null -> text
            else -> keptVariantAddress(master.playlist)?.let { address ->
                // A playlist that cannot be read here opens at the stream's own start.
                try {
                    io.openRelated(Playlists.resolve(base, address))?.use { related -> readPlaylist(related, item.uri) }?.decodeToString()
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    null
                }
            }
        }
        // A low-latency playlist is counted as FFmpeg is given it, one segment per part (#458).
        mediaText?.let { HlsLiveWindow.startIndex(HlsLowLatencyPlaylist().read(it, base) ?: it, behind.inWholeMicroseconds) }
    }
    // The pictures are read through the item's own reader, as its segments are (#433).
    val thumbnails = HlsThumbnails.choose(hlsImageStreams(text))?.let { HlsThumbnails(io, base, it) }
    return HlsOpen(
        PlaylistMediaIo(playlist.encodeToByteArray(), owner = io, beside = ahead), base, related, ledger, variants, master?.chosen,
        hlsCameraAngles(master?.variants.orEmpty()).filter { angle -> variants.any { it.angle == angle.index } }.takeIf { it.size > 1 }.orEmpty(),
        thumbnails, times, switch,
        start = start,
        window = window,
        liveStartIndex = liveStartIndex,
        keys = io.keys,
        protectedPart = { io.protectedPart },
        sessionData = hlsSessionData(whole, base),
        captionServices = hlsClosedCaptions(master?.playlist ?: text, base),
        container = streamKindOf(whole),
    )
}

/**
 * A master that plays with the sounds that are there: [lost] says why each other one is not, by the address
 * of its playlist, and [passedOver] why a variant has none, by its index.
 */
private class SoundsThere(
    val master: HlsMaster?,
    val text: String,
    val refused: Set<Int>,
    val lost: Map<String, String> = emptyMap(),
    val passedOver: Map<Int, String> = emptyMap(),
)

/**
 * The master [text] without the sounds of its kept variant that [lost] gives a reason for, because FFmpeg
 * opens no stream that names a sound with no header (#1834). A variant that loses every sound gives way to
 * another one with a sound of its own, and with none, it plays silent. A film does not give way to a variant
 * that is sound alone.
 */
private suspend fun soundsThere(
    master: HlsMaster,
    text: String,
    refused: Set<Int>,
    mayChange: Boolean,
    base: String,
    lost: suspend (address: String) -> String?,
    keep: suspend (String, Set<Int>) -> HlsMaster?,
): SoundsThere {
    val known = HashMap<String, String?>()
    val passedOver = LinkedHashMap<Int, String>()
    var kept = master
    var out = text
    val first = master.variants[master.chosen]
    val noFilm = master.variants.indices.filterTo(HashSet()) { index ->
        val variant = master.variants[index]
        !first.audioOnly && (variant.audioOnly || first.height != null && variant.height == null && variant.codecs.isEmpty())
    }
    while (true) {
        val sounds = soundsOf(kept.playlist).associateBy { Playlists.resolve(base, it.getValue("URI")) }
        val asked = sounds.keys.filter { it !in known }
        // With no dispatcher to come back on, as in FFmpeg's own reads on the web, nothing may wait.
        if (currentCoroutineContext()[ContinuationInterceptor] == null) {
            for (address in asked) known[address] = lost(address)
        } else {
            coroutineScope { asked.map { address -> address to async { lost(address) } }.forEach { (address, answer) -> known[address] = answer.await() } }
        }
        val gone = sounds.filterKeys { known[it] != null }
        if (gone.isEmpty()) return SoundsThere(kept, out, refused + passedOver.keys, known.reasons(), passedOver)
        if (gone.size == sounds.size && mayChange) {
            val passed = refused + passedOver.keys + kept.chosen + noFilm
            val next = keep(text, passed)
            if (next != null && next.chosen !in passed) {
                passedOver[kept.chosen] = known.getValue(gone.keys.first()).orEmpty()
                kept = next
                continue
            }
            // No variant has a sound that is there, so the first choice plays.
            passedOver.clear()
            kept = master
        }
        out = HlsProtectedReader.without(text, soundsOf(text).filterTo(HashSet()) { known[Playlists.resolve(base, it.getValue("URI"))] != null })
        return SoundsThere(keep(out, refused + passedOver.keys) ?: kept, out, refused + passedOver.keys, known.reasons(), passedOver)
    }
}

private fun Map<String, String?>.reasons(): Map<String, String> = entries.mapNotNull { (address, reason) -> reason?.let { address to it } }.toMap()

/** Why the media playlist at [address] or its first header cannot be read, or null. FFmpeg gets what was read here. */
private suspend fun lostTrack(address: String, ahead: HlsOpensAhead, failover: HlsFailover): String? = try {
    failover.open(address) { ahead.hold(it) }?.let { playlist ->
        firstHeader(readPlaylist(playlist, address).decodeToString(), playlist.location ?: address)?.let { checkHeader(it, ahead, failover) }
    }
    null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    // A protected sound is refused as such when FFmpeg asks for it.
    if (failure.refusesProtection || failure is IllegalArgumentException) null else failure.message ?: failure.toString()
}

/** Reads [header] for FFmpeg to get, and throws when it cannot be read. */
private suspend fun checkHeader(header: HlsInit, ahead: HlsOpensAhead, failover: HlsFailover) {
    val held = failover.open(header.address) { ahead.hold(it, header.offset, header.length) } ?: return
    val head = ByteArray(WEB_PAGE_HEAD)
    val count = held.read(head, 0, head.size)
    check(count > 0) { "${header.address.substringBefore('?').substringAfterLast('/')} is empty" }
    check(!isWebPage(head.copyOf(count))) { "a web page came in place of ${header.address.substringBefore('?').substringAfterLast('/')}" }
}

/** The header that the first segment of the media playlist [text], read from [base], needs, or null. */
internal fun firstHeader(text: String, base: String): HlsInit? =
    readSwitchablePlaylist(text, base, "map", "segment", keepUpToAMap = true)?.segments?.firstOrNull()?.init

/** The tracks of the master [text] that have a playlist of their own, by the address of it (#1829). */
private fun renditionsOf(text: String, base: String): Map<String, HlsRendition> =
    text.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { parseHlsAttributes(it.substringAfter(':')) }
        .mapNotNull { rendition ->
            val kind = when (rendition["TYPE"]) {
                "AUDIO" -> TrackKind.Audio
                "SUBTITLES" -> TrackKind.Subtitle
                "VIDEO" -> TrackKind.Video
                else -> return@mapNotNull null
            }
            rendition["URI"]?.let { Playlists.resolve(base, it) to HlsRendition(kind, rendition["LANGUAGE"]) }
        }
        .toMap()

/** A track that has a playlist of its own. */
internal class HlsRendition(val kind: TrackKind, val language: String?)

/** What each media playlist that the master [text] names is: a variant of [master], or a sound of its own. */
private fun playlistsOf(master: HlsMaster, text: String, base: String): Map<String, HlsOpensAhead.Kind> = buildMap {
    for (sound in soundsOf(text)) put(Playlists.resolve(base, sound.getValue("URI")), HlsOpensAhead.Kind.Sound)
    for (address in master.addresses) put(Playlists.resolve(base, address), HlsOpensAhead.Kind.Variant)
    keptVariantAddress(master.playlist)?.let { put(Playlists.resolve(base, it), HlsOpensAhead.Kind.Variant) }
}

/** The attributes of each sound that the master [text] keeps in a playlist of its own. */
private fun soundsOf(text: String): List<Map<String, String>> =
    text.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { parseHlsAttributes(it.substringAfter(':')) }
        .filter { it["TYPE"] == "AUDIO" && it["URI"] != null }
        .toList()

/**
 * Asks [ahead] for the playlists FFmpeg reads of the kept [master]: the variant's, and each sound's.
 * The variant's media follows, and that of the sound that plays by itself.
 */
private fun askAhead(master: HlsMaster, base: String, ahead: HlsOpensAhead) {
    if ("#EXT-X-START:" in master.playlist || "{$" in master.playlist) return
    keptVariantAddress(master.playlist)?.let { ahead.expectPlaylist(Playlists.resolve(base, it), andItsStart = true) }
    val sounds = soundsOf(master.playlist)
    val playing = sounds.firstOrNull { it["DEFAULT"] == "YES" } ?: sounds.firstOrNull()
    for (sound in sounds.take(MOST_SOUNDS_AHEAD)) {
        ahead.expectPlaylist(Playlists.resolve(base, sound.getValue("URI")), andItsStart = sound === playing)
    }
}

/** A stream with more languages than this reads the playlists of the others when their turn comes. */
private const val MOST_SOUNDS_AHEAD = 3

/**
 * The rendition playlists of the kept [master] that FFmpeg reads as the server sends them,
 * resolved against [base]: each audio and subtitle rendition that is not among [moving] (#621).
 */
private fun passedRenditions(master: String, base: String, moving: List<HlsAudioRendition>): Set<String> =
    master.lineSequence().map { it.trim() }.filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { parseHlsAttributes(it.substringAfter(':')) }
        .filter { it["TYPE"] == "AUDIO" || it["TYPE"] == "SUBTITLES" }
        .mapNotNull { rendition -> rendition["URI"]?.takeIf { uri -> moving.none { it.written == uri } } }
        .mapTo(HashSet()) { Playlists.resolve(base, it) }

/**
 * [master] without its `EXT-X-START`. FFmpeg takes that tag for a media playlist's, and then refuses
 * the master's first variant as "Master Playlist tag found in a Media Playlist", so a master that
 * named its start never opened. The start is read here instead (#627).
 */
private fun withoutStartTag(master: String): String =
    if ("#EXT-X-START:" !in master) master else master.split('\n').filterNot { it.trim().startsWith("#EXT-X-START:") }.joinToString("\n")

/** The address the kept [master] playlist gives its one variant, as written, or null. */
private fun keptVariantAddress(master: String): String? {
    val lines = master.split('\n').map { it.trim() }
    val tag = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
    if (tag < 0) return null
    return (tag + 1 until lines.size).map { lines[it] }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
}

/**
 * Where an HLS item asks to start (#627). A media playlist says so in itself, which the open reads
 * at once. A master's kept variant says so in its own playlist, which FFmpeg reads through the
 * opener during its open, so [read] takes the first text read from [variantAddress], with the
 * master's own tag standing in when that playlist names none. A rendition's playlist, which FFmpeg
 * may read first, does not count.
 */
internal class HlsStart(private val variantAddress: String?, private val master: String?, initial: Long?) {
    private val found = atomic<Long?>(initial)
    private val read = atomic(variantAddress == null)

    /** The playlist at [address] was read whole as [text]. */
    fun read(address: String, text: String) {
        if (address != variantAddress || !read.compareAndSet(false, true)) return
        found.value = hlsSuggestedStartUs(text, master)
    }

    /** The start in microseconds, or null when nothing names one or the playlist was not read yet. */
    val startUs: Long? get() = found.value
}

/**
 * Opens [address] through [io] for FFmpeg. A reader that was redirected
 * hands FFmpeg its new address as the bridge's location, and FFmpeg resolves a playlist's
 * addresses against it after it has put in the playlist's variables, exactly as it does after a
 * redirect its own `http` follows. The playlist reaches FFmpeg as the server sent it.
 */
private suspend fun openRelatedIo(
    io: MediaIo,
    ahead: HlsOpensAhead,
    address: String,
    offset: Long,
    length: Long?,
    ledger: HlsLedger,
    failover: HlsFailover,
    times: HlsTimeOfDay,
    switch: HlsVariantSwitch?,
    reads: HlsLowLatencyReads?,
    start: HlsStart,
    window: HlsLiveWindow,
): MediaIo? {
    // The kept variant's playlist and segments are at addresses the switch gave them (#464).
    val owner = switch?.takeIf { it.owns(address) }
    // The address a warning names is the stream's, never one the switch made up.
    suspend fun named(): String = owner?.nameOf(address) ?: address
    // A byte range opens at its offset, as KiteFFmpeg then seeks there, or whole from byte 0.
    val ranged = offset != 0L || length != null
    suspend fun openAt(target: String): MediaIo? =
        if (ranged) ahead.open(target, offset, length) else ahead.open(target)
    val missing = if (owner == null) ledger.missing(address, offset) else null
    suspend fun open(): MediaIo? = when {
        owner != null -> owner.open(address)
        missing != null -> MissingSegment(missing)
        // A rendition playlist FFmpeg reads as sent is cut to the run served (#621).
        switch != null && switch.passesThrough(address) -> switch.passThrough(address) {
            when {
                reads != null -> reads.open(address)
                failover.isEmpty -> ahead.open(address)
                else -> failover.open(address) { target -> ahead.open(target) }
            }
        }
        reads != null && reads.owns(address) -> reads.open(address)
        failover.isEmpty -> openAt(address)
        else -> failover.open(address) { target -> openAt(target) }
    }
    val related = try {
        ledger.askingAgain(address, { named() }) { open() }
    } catch (failure: Throwable) {
        if (failure is CancellationException) throw failure
        throw ledger.failed(named(), failure)
    }
    if (related == null) {
        val detail = "the reader's openRelated refused the address"
        // A reader that names no location most likely never overrode openRelated, and then no address
        // of the stream can be read, so the open says so rather than skip segment after segment (#1211).
        if (io.location == null && !ledger.opened) {
            throw ledger.refuse(PlaybackException(PlaybackError.SourceUnavailable(named(), null, "$detail; an HLS stream needs a MediaIo that overrides it")))
        }
        ledger.failed(named(), detail)
        return null
    }
    ledger.opened = true
    if (related is MissingSegment) {
        ledger.gap(named(), related.durationMicros)
        return related
    }
    times.opened(address)
    window.opened(address)
    // A playlist among the addresses, a variant's or a live reload, gives its dates (#444).
    val shown = named()
    // FFmpeg skips the `emsg` boxes that carry the ID3 tags of a fragmented MP4 segment (#1416).
    val ledgered = LedgeredMediaIo(related, shown, ledger, fromStart = !ranged)
    // The segments of a low-latency DASH stream are read while they are written (#1406).
    val whole = if (!ranged && related !is ArrivingFragments && window.arriving && !address.endsWith(".m3u8")) ArrivingFragments(ledgered) else ledgered
    val tagged = readId3Boxes(whole, offset) { at, tag -> times.foundTag(address, offset, at, tag) }
    val dated = PlaylistDates(tagged, address, related.location ?: address, times) { text ->
        if (namesAKey(text)) ledger.encrypted = true
        ledger.read(address, text)
        if (owner == null) ledger.readGaps(address, text, related.location ?: address)
        start.read(address, text)
        window.read(address, text, related.location ?: address)
    }
    return dated
}

/** Whether the segments of the playlist [text] are encrypted, so their first bytes do not tell what they are. */
private fun namesAKey(text: String): Boolean = text.lineSequence().any { it.startsWith("#EXT-X-KEY:") && "METHOD=NONE" !in it }

/** Reads [io] to its end, refusing a playlist larger than [MAX_PLAYLIST_BYTES]. */
internal suspend fun readPlaylist(io: MediaIo, label: String): ByteArray {
    // One byte more than a declared size, so the end shows without a copy.
    val declared = io.size
    var buffer = ByteArray(if (declared != null && declared in 1..MAX_PLAYLIST_BYTES) declared.toInt() + 1 else 65_536)
    var filled = 0
    while (true) {
        if (filled == buffer.size) {
            if (filled > MAX_PLAYLIST_BYTES) {
                throw PlaybackException(
                    PlaybackError.NotMedia(label, "the playlist is larger than $MAX_PLAYLIST_BYTES bytes"),
                )
            }
            buffer = buffer.copyOf(minOf(buffer.size * 2, MAX_PLAYLIST_BYTES + 1))
        }
        val count = io.read(buffer, filled, buffer.size - filled)
        when {
            count < 0 -> break
            // Nothing yet, and more may come.
            count == 0 -> delay(1)
            else -> filled += count
        }
    }
    if (filled > MAX_PLAYLIST_BYTES) {
        throw PlaybackException(PlaybackError.NotMedia(label, "the playlist is larger than $MAX_PLAYLIST_BYTES bytes"))
    }
    return buffer.copyOf(filled)
}

/**
 * A playlist already read into memory, standing in for [owner], the reader that read it. Closing it
 * closes [owner], and [beside] before it.
 */
internal class PlaylistMediaIo(private val bytes: ByteArray, private val owner: MediaIo, private val beside: AutoCloseable? = null) : MediaIo {
    private var position = 0
    override val size: Long get() = bytes.size.toLong()
    override val seekable: Boolean get() = true
    override val location: String? get() = owner.location
    override val contentType: String? get() = owner.contentType

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= bytes.size) return -1
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun seek(position: Long) {
        require(position in 0L..size) { "seek to $position outside 0..$size" }
        this.position = position.toInt()
    }

    override suspend fun openRelated(uri: String): MediaIo? = owner.openRelated(uri)
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = owner.openRelated(uri, offset, length)

    override fun close() {
        beside?.close()
        owner.close()
    }
}

/** The files whose content is text, which can be empty by right and give no packets of the demuxer. */
private val TEXT_FILES = listOf(".vtt", ".webvtt", ".srt", ".ttml", ".m3u8", ".key")

/**
 * Whether [head] begins a file that a stream can have: MPEG-TS, a box of MP4, WebM, Ogg, a frame of MPEG,
 * AAC or Dolby sound, an ID3 tag, a picture or text.
 */
private fun startsLikeMedia(head: ByteArray): Boolean {
    fun at(index: Int): Int = if (index < head.size) head[index].toInt() and 0xFF else -1
    fun starts(vararg bytes: Int): Boolean = bytes.indices.all { at(it) == bytes[it] }
    if ((0 until TS_PACKET).any { at(it) == 0x47 && at(it + TS_PACKET) == 0x47 }) return true
    if ((4..7).all { at(it).toChar().let { letter -> letter in 'a'..'z' || letter in 'A'..'Z' || letter == ' ' } }) return true
    return at(0) == 0xFF && at(1) >= 0xD8 || starts(0x0B, 0x77) || starts(0x77, 0x0B) || starts(0x1A, 0x45, 0xDF, 0xA3) ||
        starts(0x1F, 0x43, 0xB6, 0x75) || starts(0x89, 0x50, 0x4E, 0x47) || head.decodeToString(0, 4) in setOf("ID3\u0003", "ID3\u0004", "OggS", "fLaC", "RIFF") ||
        head.decodeToString().trimStart('\uFEFF', ' ', '\n', '\r').let { it.startsWith("WEBVTT") || it.startsWith("<") }
}

private const val TS_PACKET = 188

/** How much longer than its stated segments a gap of the stream can be. */
private const val GAP_TOLERANCE_MICROS = 1_000_000L

/** A related reader whose failures and deliveries [ledger] records under [address]. */
private class LedgeredMediaIo(
    private val upstream: MediaIo,
    private val address: String,
    private val ledger: HlsLedger,
    /** Whether the file is read from its first byte. */
    private var fromStart: Boolean,
) : MediaIo {
    private var started = false
    private var ended = false
    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    /** The first bytes, read before the first answer: FFmpeg's side can ask for as few as eight. */
    private var head = ByteArray(0)
    private var headGiven = 0

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (!started && !ended) {
            head = gather()
            if (head.isEmpty()) {
                ended = true
                // A text file of subtitles with no line in it can be empty by right.
                if (fromStart && !holdsText) ledger.failed(address, "the file is empty", gone = true)
                return -1
            }
            check(head)
            started = true
            ledger.delivered(address)
        }
        if (headGiven < head.size) {
            val count = minOf(length, head.size - headGiven)
            head.copyInto(into, offset, headGiven, headGiven + count)
            headGiven += count
            return count
        }
        return readOn(into, offset, length).also { if (it > 0) ledger.delivered(address) }
    }

    private suspend fun readOn(into: ByteArray, offset: Int, length: Int): Int = try {
        upstream.read(into, offset, length)
    } catch (failure: Throwable) {
        if (failure is CancellationException) throw failure
        throw ledger.failed(address, failure)
    }

    private suspend fun gather(): ByteArray {
        val bytes = ByteArray(WEB_PAGE_HEAD)
        var filled = 0
        while (filled < bytes.size) {
            val count = readOn(bytes, filled, bytes.size - filled)
            if (count < 0) break
            // Nothing yet, and more may come.
            if (count == 0) delay(1)
            filled += count
        }
        return bytes.copyOf(filled)
    }

    private fun check(head: ByteArray) {
        // A network that asks for a login answers every request with its page (#1828).
        if (isWebPage(head)) throw ledger.notMedia(address, "a web page came in place of the file", contentType ?: "text/html")
        if (startsLikeHls(head)) return
        // FFmpeg reads the MP4 files of a stream as one, so a bad one covers all after it (#1832).
        // A head this short proves nothing, and can be the key of the segments after it.
        if (fromStart && !holdsText && !ledger.encrypted && head.size >= 2 * TS_PACKET) {
            if (startsLikeMedia(head)) ledger.knownMedia = true
            else if (ledger.knownMedia) throw ledger.notMedia(address, "the file holds no media")
        }
        ledger.segmentStarted()
    }

    private val holdsText = address.substringBefore('?').let { path -> TEXT_FILES.any { path.endsWith(it, ignoreCase = true) } }

    override suspend fun seek(position: Long) {
        headGiven = head.size
        // Read from another place, the first bytes do not tell what the file is.
        if (!started && position != 0L) fromStart = false
        upstream.seek(position)
    }

    override fun close() = upstream.close()
}

/**
 * A related reader that hands [times] the text it delivers when that text is an HLS playlist
 * (#444): a copy is kept from the first bytes, if they start one, until the end of the reader, and
 * read there. Anything else passes through with nothing kept. [base] is where the playlist's
 * addresses resolve, the address FFmpeg asked for after any redirect.
 */
internal class PlaylistDates(
    private val upstream: MediaIo,
    private val address: String,
    private val base: String,
    private val times: HlsTimeOfDay,
    /** Reads the whole text of a playlist as it ends. */
    private val check: (String) -> Unit = {},
) : MediaIo {
    /** The text so far while it may be a playlist, and null once it is not or once it was read. */
    private var copy: ByteArray? = ByteArray(0)
    private var copied = 0

    override val size: Long? get() = upstream.size
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        val count = upstream.read(into, offset, length)
        val kept = copy ?: return count
        when {
            count < 0 -> {
                copy = null
                val text = kept.decodeToString(0, copied)
                check(text)
                times.read(address, text, base)
            }
            count > 0 -> keep(kept, into, offset, count)
        }
        return count
    }

    private fun keep(kept: ByteArray, from: ByteArray, offset: Int, count: Int) {
        if (copied < HLS_SNIFF_BYTES) {
            // Decided on the first bytes, so a segment costs a copy of those alone.
            val head = ByteArray(minOf(HLS_SNIFF_BYTES, copied + count))
            kept.copyInto(head, 0, 0, copied)
            from.copyInto(head, copied, offset, offset + head.size - copied)
            if (head.size == HLS_SNIFF_BYTES && !startsLikeHls(head)) {
                copy = null
                return
            }
        }
        if (copied + count > MAX_PLAYLIST_BYTES) {
            copy = null
            return
        }
        val target = if (copied + count > kept.size) kept.copyOf(maxOf(copied + count, kept.size * 2, 4_096)) else kept
        from.copyInto(target, copied, offset, offset + count)
        copied += count
        copy = target
    }

    override suspend fun seek(position: Long) {
        // FFmpeg reads a playlist from its start to its end; a reader it moves is not one.
        if (position != copied.toLong()) copy = null
        upstream.seek(position)
    }

    override fun close() = upstream.close()
}

/**
 * What happened to the addresses an HLS stream named.
 *
 * FFmpeg's HLS demuxer skips a segment it cannot read and carries on, so a stream whose server
 * stopped answering would end as if it were complete. The ledger warns for each failure, counts
 * the failures since the last byte arrived, and [failureAtEnd] turns an end reached while that
 * count is not zero into an error.
 */
internal class HlsLedger(
    private val label: String,
    /** The tracks that have a playlist of their own, by its address. */
    private val renditions: Map<String, HlsRendition> = emptyMap(),
    /** How long a live playlist that went missing is asked for. */
    private val patience: Duration = Duration.ZERO,
) {
    private val failuresInARow = atomic(0)

    /** How many of [failuresInARow] are files that the server says it does not have (#1827). */
    private val goneInARow = atomic(0)

    /** Whether a playlist of the stream names a key, so its files hold bytes that look like nothing. */
    @kotlin.concurrent.Volatile
    var encrypted = false

    /** Whether a file of the stream was [startsLikeMedia], so one that does not is broken. */
    @kotlin.concurrent.Volatile
    var knownMedia = false

    /** What asks for a seek's segments together, or null for a stream it does not know (#1862). */
    @kotlin.concurrent.Volatile
    var ahead: HlsOpensAhead? = null

    /** A playlist the stream named that is protected by digital rights management, once one was read (#624). */
    private val protectedBy = atomic<PlaybackException?>(null)

    /** The refusal of a protected playlist, which the open and the reads throw in place of what FFmpeg made of it. */
    val refusal: PlaybackException? get() = protectedBy.value

    /** Records [refusal] for the stream, and answers it for the read to throw. */
    fun refuse(refusal: PlaybackException): PlaybackException {
        protectedBy.compareAndSet(null, refusal)
        return protectedBy.value ?: refusal
    }

    /** The request FFmpeg waits for now, the one for the next segment most often, or null. */
    private val running = atomic<Job?>(null)

    /** Runs [block] so that [cutRequest] can end it while its reader outlives it, on [lifetime]. */
    fun <T> request(lifetime: Job, block: suspend () -> T): T {
        val call = Job(lifetime)
        running.value = call
        return try {
            blockingIn(call, block)
        } finally {
            running.compareAndSet(call, null)
            call.complete()
        }
    }

    /**
     * Ends the request that runs, for a seek that cuts a slow read short (#1145): a segment that
     * still waits for its answer is no reader yet, so the cut of the open ones misses it. Call it
     * after the source's own cut. Without that, FFmpeg takes the failure for a lost segment and
     * goes on to the next one.
     */
    fun cutRequest() {
        running.value?.cancel()
    }

    /** Whether the reader opened any address of the stream (#1211). */
    private val anyOpened = atomic(false)
    var opened: Boolean
        get() = anyOpened.value
        set(value) {
            anyOpened.value = value
        }

    /** The files of the stream whose bytes started to arrive, playlists left out. [SegmentJoints] counts by it. */
    private val startedSegments = atomic(0)
    val segments: Int get() = startedSegments.value

    fun segmentStarted() {
        startedSegments.incrementAndGet()
    }

    private val lastFailure = atomic<String?>(null)

    /** The exception of [lastFailure], when there was one. */
    private val lastCause = atomic<Throwable?>(null)

    /** [detail] as the error of [uri], for the reason that the last failure had (#1802). */
    private fun unavailable(uri: String, cause: Throwable?, detail: String?): PlaybackException {
        val last = PlaybackError.SourceUnavailable(uri, lastCause.value)
        return PlaybackException(PlaybackError.SourceUnavailable(uri, cause, detail, last.reason, last.httpStatus, last.retryAfterMillis))
    }
    private val lock = SynchronizedObject()

    /** Whether the stream's playlists number their discontinuities differently, so none is cut into runs (#621). */
    private val numberedApart = atomic(false)

    /** The stream's playlists number their discontinuities differently: the stream ends where they part, with an error (#621). */
    fun apart() {
        numberedApart.value = true
    }

    /** Warnings from before a sink was attached, which happens after the open. */
    private val early = ArrayList<PlaybackWarning>()
    private var sink: ((PlaybackWarning) -> Unit)? = null

    /**
     * Records [failure] of [address], and answers what the read throws. A stream whose protection the
     * keys do not take off fails as a whole, so that is its refusal and no lost segment (#1514).
     */
    fun failed(address: String, failure: Throwable): Throwable {
        if (failure.refusesProtection) return refuse(failure as PlaybackException)
        failed(address, failure.message ?: failure.toString(), gone = failure.cause is ResourceGone)
        lastCause.value = failure
        return failure
    }

    /** The variant at [index] of the stream cannot be read, for [detail], so the open takes another one (#1834). */
    fun variantFailed(index: Int, detail: String) {
        failuresInARow.incrementAndGet()
        lastFailure.value = detail
        lastCause.value = null
        noMedia.value = false
        warn(PlaybackWarning.VariantUnavailable(index, PlaybackError.SourceUnavailable(label, null, detail)))
    }

    /** Whether the last failure was a file that arrived and holds no media. */
    private val noMedia = atomic(false)

    /** The content type of the last file that arrived and is a web page, or null when it was another file. */
    private val pageType = atomic<String?>(null)

    /** [failed], for a file that arrived with [detail] in place of media. [webPage] is the content type of a web page. */
    fun notMedia(address: String, detail: String, webPage: String? = null): Throwable {
        val failure = failed(address, IllegalStateException(detail))
        noMedia.value = true
        pageType.value = webPage?.substringBefore(';')?.trim()
        return failure
    }

    /** With [gone], asking again brings the same nothing: the server does not have the file, or has it empty. */
    fun failed(address: String, detail: String, gone: Boolean = false) {
        failuresInARow.incrementAndGet()
        if (gone) goneInARow.incrementAndGet()
        lastFailure.value = detail
        lastCause.value = if (gone) ResourceGone() else null
        noMedia.value = false
        val rendition = renditions[address]?.takeIf { address !in loaded.value }
        // FFmpeg leaves out a track whose playlist does not load (#1829).
        warn(if (rendition != null) PlaybackWarning.TrackUnavailable(rendition.kind, rendition.language, address, detail) else PlaybackWarning.SegmentSkipped(address, detail))
    }

    /** The addresses that delivered something. */
    private val loaded = atomic(emptySet<String>())

    /** The target duration of each live playlist, by the address FFmpeg asks for it at. */
    private val live = atomic(emptyMap<String, Duration>())

    /** The playlist at [address] was read whole as [text]. */
    fun read(address: String, text: String) {
        val target = if ("#EXT-X-ENDLIST" in text) null else TARGET.find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.seconds
        live.update { known -> if (target == null) known - address else known + (address to target) }
    }

    /**
     * Runs [open] for [address]. An encoder that restarts deletes its playlist for a moment, so a live
     * playlist that was there before and is gone is asked for again, until [patience] is over (#1892).
     */
    suspend fun askingAgain(address: String, named: suspend () -> String, open: suspend () -> MediaIo?): MediaIo? {
        val target = live.value[address] ?: return open()
        val began = TimeSource.Monotonic.markNow()
        // FFmpeg waited up to a target duration before it asked, and the player counts from there.
        val patience = maxOf(patience - target, patience / 2)
        var said = false
        while (true) {
            val failure = try {
                return open()
            } catch (failure: Exception) {
                if (failure.cause !is ResourceGone) throw failure
                failure
            }
            val pause = target.coerceIn(1.seconds, 10.seconds) / 2
            // Not as gone: a stream whose playlist is lost ends with an error, however few its failures.
            if (began.elapsedNow() + pause >= patience) throw IllegalStateException("the live playlist went missing: ${failure.message}", failure)
            if (!said) warn(PlaybackWarning.PlaylistMissing(named(), failure.message ?: failure.toString()))
            said = true
            delay(pause)
        }
    }

    /** The segments that each playlist read as the server sent it marks as missing, by address and offset, with their length. */
    private val marked = atomic(emptyMap<String, Map<Pair<String, Long>, Long>>())

    /** How much of the stream it marked as missing so far, in microseconds. */
    private val missingMicros = atomic(0L)

    /** Notes the segments that the playlist [text] at [address] marks as missing (#1708). */
    fun readGaps(address: String, text: String, base: String) {
        val gaps = if ("#EXT-X-GAP" !in text) {
            emptyMap()
        } else {
            val plain = HlsVariables.of(text, base).replaceIn(text).lineSequence().filterNot { it.startsWith("#EXT-X-DEFINE:") }.joinToString("\n")
            readSwitchablePlaylist(plain, base, "map", "segment", keepUpToAMap = true)?.segments.orEmpty()
                .filter { it.gap }.associate { (it.address to it.offset) to it.durationMicros }
        }
        marked.update { known -> if (gaps.isEmpty()) known - address else known + (address to gaps) }
    }

    /** How long the segment at [offset] of [address] is when its playlist marks it as missing, or null. */
    fun missing(address: String, offset: Long): Long? = marked.value.values.firstNotNullOfOrNull { it[address to offset] }

    /** FFmpeg went over the segment at [address], which the stream marks as missing. It is no failure. */
    fun gap(address: String, durationMicros: Long) {
        missingMicros.addAndGet(durationMicros)
        warn(PlaybackWarning.StreamGap(address))
    }

    /** Whether the stream marked as much as [micros] as missing, give or take what a segment's stated length is off. */
    fun leftOut(micros: Long): Boolean = missingMicros.value.let { it > 0 && micros <= it + GAP_TOLERANCE_MICROS }

    /** The encoder behind the live playlist at [address] started its numbers again (#1890). */
    fun restarted(address: String) = warn(PlaybackWarning.LiveStreamRestarted(address))

    private fun warn(warning: PlaybackWarning) {
        val target = synchronized(lock) {
            sink ?: run {
                if (early.size < MAX_EARLY_WARNINGS) early += warning
                null
            }
        }
        target?.invoke(warning)
    }

    /** The file at [address] brought bytes. */
    fun delivered(address: String) {
        if (address in renditions && address !in loaded.value) loaded.update { it + address }
        failuresInARow.value = 0
        goneInARow.value = 0
    }

    /** Sends the warnings so far to [target], and every later one. */
    fun attach(target: (PlaybackWarning) -> Unit) {
        val pending = synchronized(lock) {
            sink = target
            early.toList().also { early.clear() }
        }
        pending.forEach(target)
    }

    /**
     * The error for an open of [uri] that FFmpeg gave up as [cause] while the last addresses failed, or
     * null when bytes arrived after them. FFmpeg says "invalid data" in both cases.
     */
    fun failureAtOpen(uri: String, cause: Throwable): PlaybackException? =
        when {
            failuresInARow.value == 0 -> null
            noMedia.value -> PlaybackException(PlaybackError.NotMedia(uri, lastFailure.value, pageType.value))
            else -> unavailable(uri, cause, lastFailure.value)
        }

    /**
     * The error for a stream that ended while its last addresses failed, or null when it ended whole. A
     * playlist that names one file more than the server has ends whole, also when the picture and the
     * sound are separate files (#1827). More of them in a row look like a server that stopped.
     */
    fun failureAtEnd(): PlaybackException? {
        refusal?.let { return it }
        if (numberedApart.value) {
            // Not a network failure, so nothing opens the stream again for it.
            return PlaybackException(PlaybackError.NotMedia(label, "the stream's playlists number their discontinuities differently"))
        }
        val failures = failuresInARow.value
        if (failures == 0 || failures <= MOST_GONE_AT_END && goneInARow.value == failures) return null
        return unavailable(label, null, "the stream ended after $failures of its addresses failed in a row; the last failure: ${lastFailure.value}")
    }

    private companion object {
        const val MAX_EARLY_WARNINGS = 16
        const val MOST_GONE_AT_END = 2
        val TARGET = Regex("#EXT-X-TARGETDURATION:([0-9.]+)")
    }
}
