package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.network.Aes128Cbc
import io.github.yuroyami.kiteplayer.network.HlsInit
import io.github.yuroyami.kiteplayer.network.HlsMediaPlaylist
import io.github.yuroyami.kiteplayer.network.HlsSegment
import io.github.yuroyami.kiteplayer.network.HlsVariant
import io.github.yuroyami.kiteplayer.network.StandInLatency
import io.github.yuroyami.kiteplayer.network.StreamKeys
import io.github.yuroyami.kiteplayer.network.parseHlsAttributes
import io.github.yuroyami.kiteplayer.network.readSwitchablePlaylist
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import io.github.yuroyami.kiteplayer.webm.Webm
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.abs

/*
 * Moving an HLS stream to another variant without opening it again (#464).
 *
 * FFmpeg reads the playlist of a stream that has ended once and never again, so a playlist that
 * named another variant's segments later would not be seen. The master playlist FFmpeg is given
 * therefore names one variant at an address of the player's own, and the playlist served there
 * names every segment at such an address too, by its sequence number. Which variant's bytes a
 * segment address gives is decided when FFmpeg asks for it. RFC 8216, section 6.2.4, has the
 * variants of a stream hold the same content on the same timestamps, so the reader goes on as if
 * nothing changed, and an MPEG-TS decoder takes the new picture size from the parameter sets each
 * segment starts with.
 *
 * FFmpeg's MP4 reader keeps the first initialization it is given, so fragments of another variant
 * do not fit it. From the first move on, every MP4 segment is therefore written again for that
 * first initialization, with its own variant's parameter sets in band, as [Fmp4Rewrite] says. The
 * first variant's segments are written that way too, because a decoder that has played another
 * variant keeps that one's parameter sets until it is given others.
 *
 * FFmpeg's Matroska reader keeps the first header too. A WebM cluster names its track by number
 * and counts time in the header's scale, so the clusters of another variant follow as they are
 * when those agree, and with the first header's track numbers written in when only those differ
 * (#566).
 *
 * An audio rendition moves with the variant (#859). When the variants' `AUDIO` groups name other
 * renditions, a packager's bit rate tiers of one sound, the master FFmpeg reads names each moving
 * rendition at an address of the player's own too. Its segments then come from the rendition that
 * the variant playing names, written for the rendition's first initialization as a variant's are.
 *
 * The served playlist keeps its `EXT-X-KEY` lines for the whole playback, so FFmpeg decrypts every
 * segment itself, in C, as it streams (#866). Each address therefore gives bytes encrypted under the
 * key and IV that the playlist FFmpeg read last names for it. Until the stream moves, a segment and
 * the initialization pass through as the server sent them. A segment that is written again is
 * decrypted, written, and encrypted again under the served key and IV, and so is one whose own key
 * or IV differs from the served ones.
 */

/**
 * True when a reader that plays [from] can go on with the segments of [to]: the same segments by
 * number, each as long and cut the same way, and encrypted the same way where FFmpeg decrypts
 * them, which is in a playlist with no `EXT-X-MAP`. An ended playlist must match whole. A live one
 * must match where the two overlap, and by date too where both state one.
 */
internal fun sameSegments(from: HlsMediaPlaylist, to: HlsMediaPlaylist): Boolean {
    if (from.ended != to.ended || (from.init == null) != (to.init == null)) return false
    if (from.segments.isEmpty() || to.segments.isEmpty()) return false
    if (from.ended && (from.segments.size != to.segments.size || from.segments[0].sequence != to.segments[0].sequence)) return false
    var shared = 0
    for (segment in from.segments) {
        val other = to.at(segment.sequence) ?: continue
        shared++
        if (abs(segment.durationMicros - other.durationMicros) > SEGMENT_TOLERANCE_MICROS) return false
        if (from.ended && abs(segment.startMicros - other.startMicros) > SEGMENT_TOLERANCE_MICROS) return false
        if (segment.discontinuity != other.discontinuity) return false
        if (from.init == null && segment.key != other.key) return false
        val date = segment.dateMicros
        val otherDate = other.dateMicros
        if (date != null && otherDate != null && abs(date - otherDate) > SEGMENT_TOLERANCE_MICROS) return false
    }
    return shared > 0
}

/** How far two variants' segment boundaries may lie apart: under two frames at 30 frames a second. */
private const val SEGMENT_TOLERANCE_MICROS = 50_000L

/** How many parts of a stream are asked for their program map at the same time. */
private const val PROGRAM_READS_AT_ONCE = 8

/**
 * An audio rendition that moves with the variant (#859): its `URI` as the master writes it, and for
 * each variant, in the master's order, the resolved address of the rendition that stands for it in
 * that variant's `AUDIO` group, or null when the group names none.
 */
internal class HlsAudioRendition(val written: String, val addresses: List<String?>)

/**
 * The audio renditions of [master] that a move between its [variants] changes (#859). Each
 * rendition with an address in the `AUDIO` group of the variant at [chosen] stands for one in each
 * other variant's group: the one of the same name and language, as a backup's does (#440). A
 * rendition that every variant shares is left out, because it never moves, unless [shared] asks for
 * it. Addresses resolve against [base].
 */
internal fun hlsAudioRenditions(
    master: String,
    variants: List<HlsVariant>,
    chosen: Int,
    base: String,
    shared: Boolean = false,
): List<HlsAudioRendition> {
    val group = variants.getOrNull(chosen)?.attributes?.get("AUDIO") ?: return emptyList()
    val renditions = master.removePrefix("\uFEFF").split('\n').map { it.trim() }
        .filter { it.startsWith("#EXT-X-MEDIA:") }
        .map { parseHlsAttributes(it.substringAfter(':')) }
        .filter { it["TYPE"] == "AUDIO" }
    return renditions.filter { it["GROUP-ID"] == group }.mapNotNull { own ->
        val written = own["URI"] ?: return@mapNotNull null
        val addresses = variants.map { variant ->
            val theirs = variant.attributes["AUDIO"] ?: return@map null
            renditions.firstOrNull { it["GROUP-ID"] == theirs && it["NAME"] == own["NAME"] && it["LANGUAGE"] == own["LANGUAGE"] }
                ?.get("URI")?.let { Playlists.resolve(base, it) }
        }
        HlsAudioRendition(written, addresses).takeIf { shared || addresses.distinct().size > 1 }
    }
}

/**
 * Serves one variant of a master playlist to FFmpeg at addresses of its own, and moves the stream
 * to another variant between two segments. See the note at the top of this file.
 *
 * A playlist may name another `EXT-X-MAP` after a discontinuity, as an inserted advertisement or an
 * encoder restart writes it (#621). FFmpeg's MP4 reader keeps the first `moov` it reads and skips
 * every later one, so each segment after such a map is written for the first map, as a variant
 * change writes it. Such a part usually starts its own times again. So once a playlist has a second
 * map, each part after the first one served moves its times to where the part before it ends.
 * FFmpeg places a part by the playlist too, but leaves one alone whose times run on.
 *
 * A live playlist is read again at every reload. A reload that gains what the switch does not
 * serve, such as a map in another codec, is served up to that map, and the stream holds its
 * variant, refusing every [request], until a reload reads whole again. Failing the reload instead
 * made FFmpeg drop the playlist for good.
 *
 * A stream is cut into stream runs at such a map instead (#621), as `HlsRuns.kt` says. The switch
 * serves one run, the one `streamRun` names, and [runs] lists them all. A finished stream serves
 * its first run by default, and a live one the run at its live edge. A live stream is cut again at
 * each reload, and the served run's playlists end once the run after it is listed.
 *
 * [addresses] are the variants' playlists, resolved, in the master's order, and [traits] their
 * `EXT-X-STREAM-INF` tags. [choose] answers the variant the player would open by itself.
 * [openAddress] opens an address the stream names.
 */
internal class HlsVariantSwitch(
    private val addresses: List<String>,
    private val traits: List<HlsVariant>,
    initial: Int,
    private val choose: () -> Int,
    private val openAddress: suspend (String) -> MediaIo?,
    /**
     * [openAddress] at a byte offset, positioned there, whose first request may carry the range
     * (#619). The default opens and seeks, which costs a byte range segment two requests.
     */
    private val openAddressAt: suspend (String, Long, Long?) -> MediaIo? = { address, offset, _ ->
        openAddress(address)?.also { opened -> if (offset != 0L) seekOrClose(opened, offset) }
    },
    /**
     * Told once, with the first address left out and why, when a stream that has ended is served
     * only up to a map the switch cannot serve (#1016).
     */
    private val leftOut: (address: String, detail: String) -> Unit = { _, _ -> },
    /** The audio renditions that move with the variant, from [hlsAudioRenditions] (#859). */
    private val renditions: List<HlsAudioRendition> = emptyList(),
    /** Where this switch's own addresses start. */
    private val root: String = ROOT,
    /** For an audio rendition, the switch of the variants, whose variant it follows. */
    private val leader: HlsVariantSwitch? = null,
    /** The stream run to serve, by its key, or null for the first (#621). See [HlsRun]. */
    private val streamRun: String? = null,
    /** The rendition playlists that FFmpeg reads as the server sends them, resolved, which are cut with the variant's (#621). */
    private val passThrough: Set<String> = emptySet(),
    /** Told when the stream's playlists number their discontinuities differently, so no run can be cut (#621). */
    private val apart: () -> Unit = {},
    /** Reads a header before the first open settles on its variant, and throws when it cannot be read (#1834). Null reads none. */
    private val checkHeader: (suspend (HlsInit) -> Unit)? = null,
    /** Told of each variant that the first open passes over. */
    private val variantLeftOut: (index: Int, address: String, detail: String) -> Unit = { _, address, detail -> leftOut(address, detail) },
    /** Whether the first open may take the next lower variant when the chosen one cannot be read (#1459). */
    private val mayStepDownAtOpen: Boolean = false,
    /** Playlists already read whole, by address, with the address each came from, which the plan reads in place of a request. */
    read: Map<String, Pair<ByteArray, String>> = emptyMap(),
    /** The variants that no key opens, which the stream never moves to (#1514). */
    private val refused: Set<Int> = emptySet(),
    /** The keys of a protected stream (#1514), or null. */
    private val keys: StreamKeys? = null,
) {
    private val lock = Mutex()
    private val target = atomic(initial)

    private val playlistAddress = "${root}variant.m3u8"
    private val initAddress = "${root}init"
    private val segmentAddress = "${root}segment/"

    /** Where the subtitle playlists of [passThrough] have their segments, when the switch places those in time. */
    private val textAddress = "${root}text/"

    /** The newest read of each subtitle playlist served with addresses under [textAddress], by its place in [passThrough]. Under [lock]. */
    private val texts = HashMap<Int, HlsMediaPlaylist>()

    /** How far the lines of each part move when they are read alone, by its discontinuity sequence number. Under [lock]. */
    private val textShifts = HashMap<Long, Long>()

    /**
     * True when a subtitle track is read with no sound and no picture beside it. FFmpeg places the lines of a part by the
     * packets of the sound and the picture, so nothing places them then, and the switch does.
     */
    @kotlin.concurrent.Volatile
    var textAlone: Boolean = false

    /** The variant whose segments FFmpeg is given, the leader's for an audio rendition. */
    private val current: Int get() = leader?.selected ?: target.value

    /** A switch for each moving audio rendition, at addresses of its own under [root]. */
    private val lanes: List<HlsVariantSwitch> = renditions.mapIndexed { index, rendition ->
        val first = rendition.addresses[initial] ?: rendition.addresses.firstNotNullOf { it }
        HlsVariantSwitch(
            rendition.addresses.map { it ?: first }, traits, initial, choose, openAddress, openAddressAt, leftOut,
            root = "${root}audio/$index/", leader = this, keys = keys,
        )
    }

    /** The switch that cuts the stream into runs: the leader of an audio rendition, else this one. */
    private val head: HlsVariantSwitch get() = leader ?: this

    /** Guards the plan of the stream runs, which is made once, before FFmpeg reads its first playlist (#621). */
    private val planLock = Mutex()

    @kotlin.concurrent.Volatile
    private var planned = false

    /** The run this open serves, or null for a stream of one run (#621). */
    @kotlin.concurrent.Volatile
    private var playing: HlsRun? = null

    /** The key [playing] had when it was picked, which [runs] keeps while the stream lists the run. */
    private var playingKey: String? = null

    /** True once a live stream lists the run after [playing], from when its playlists end. */
    @kotlin.concurrent.Volatile
    private var ending = false

    /** True when a live open serves the run it asked for, from its first segment. */
    private var fromStart = false

    /** True for a live stream whose playlists are cut again at each reload. */
    @kotlin.concurrent.Volatile
    private var streaming = false

    /** The newest read of each playlist the plan reads: the variant's, each audio rendition's, then each in [passThrough]. Under [planLock]. */
    private val latest = arrayOfNulls<PlayedPlaylist>(1 + renditions.size + passThrough.size)

    /** What each map the plan read holds, or null when it could not be read. Under [planLock]. */
    private val mapsRead = HashMap<MapKey, Held?>()

    /** The program map of each MPEG-TS part the plan read the start of, by playlist and discontinuity number, or null when it holds none. Under [planLock] (#1020). */
    private val programsRead = HashMap<String, HashMap<Long, String?>>()

    /** The last part a live stream listed before it had runs, which FFmpeg reads. Under [planLock]. */
    private var reach: Long? = null

    /** The sequence number of the first segment FFmpeg asked for. */
    @kotlin.concurrent.Volatile
    private var firstAsked: Long? = null

    /** How long a live open's run lasts from [firstAsked] up to segment [heardTo], as listed so far. Under [planLock]. */
    private var heardMicros = 0L
    private var heardTo = -1L

    @kotlin.concurrent.Volatile
    private var snapshot: SourceRuns? = null

    /** The playlists the plan read, each with the address it came from, for the first read of each. Under [planLock]. */
    private val prefetched = HashMap(read)

    /** True when the first playlist was not understood, so FFmpeg read it as the server sent it. */
    private var passedThrough = false

    /** True while the playlist FFmpeg reads goes past what the switch serves, so no move is made (#621). */
    private var frozen = false

    /** Whether the log has said once that a reload could not be served (#720). */
    private var unservedReloadSaid = false

    /** Whether [leftOut] was told (#1016). */
    private var leftOutTold = false

    /** The newest playlist read of each variant. */
    private val loaded = arrayOfNulls<Loaded>(addresses.size)

    /** The playlist FFmpeg read last. */
    private var listed: Loaded? = null

    /** The initialization FFmpeg read first, which its MP4 reader keeps for the whole stream. */
    private var init: HlsInit? = null

    /** What [init] holds, read at the first move of a stream that has one. */
    private var base: Held? = null

    /** How the segments of each variant under each map are written for [init], for the maps checked so far. */
    private val fits = HashMap<FitKey, Fit>()

    /** What each map read so far holds. */
    private val helds = HashMap<MapKey, Held>()

    /**
     * The short initializations read, as the server sent them, the least recently used first (#1858).
     * [initLock] guards them. It may be taken under [lock], and nothing is taken or read under it.
     */
    private val inits = LinkedHashMap<MapKey, ByteArray>()
    private val initLock = Mutex()

    /** True once a stream with an initialization has moved, from when its segments are written again. */
    private var rewrites = false

    /** True once a playlist had a map other than [init], from when each part's times move (#621). */
    private var layered = false

    /** The discontinuity sequence number of the first segment served, whose part keeps its times. */
    @kotlin.concurrent.Volatile
    private var anchor: Long? = null

    /** How far each later part's times move, in microseconds, by its discontinuity sequence number. */
    private val shifts = HashMap<Long, Long>()

    /** The segment read whole last, and where its pictures end as served, in microseconds. */
    private var lastEnd: Pair<Long, Long>? = null

    /** The segment served last and the playlist address it came from, or null when it was served as it is. */
    private var written: Pair<Long, String>? = null

    /** The keys read so far, by address, under a lock of their own: a move reads one with [lock] released. */
    private val fileKeys = HashMap<String, ByteArray>()
    private val keyLock = Mutex()

    private class Loaded(val variant: Int, val playlist: HlsMediaPlaylist)

    /** What an initialization holds: the tracks of an MP4 one, or the header of a WebM one. */
    private sealed interface Held {
        class Tracks(val tracks: List<Fmp4.Track>) : Held
        class Header(val header: Webm.Header) : Held
    }

    /** How a variant's segments are written for [init]: MP4 fragments by plans, WebM clusters by track numbers. */
    private sealed interface Fit {
        class Plans(val plans: List<Fmp4Rewrite.Plan>) : Fit
        class Numbers(val numbers: Map<Long, Long>) : Fit
    }

    /** The bytes a map names. */
    private data class MapKey(val address: String, val offset: Long, val length: Long?)

    /** A variant and one of its maps. */
    private data class FitKey(val variant: Int, val map: MapKey)

    private fun keyOf(map: HlsInit) = MapKey(map.address, map.offset, map.length)

    /** The variant whose segments FFmpeg is given from the next one it asks for. */
    val selected: Int get() = target.value

    /** True for an address this switch serves. */
    fun owns(address: String): Boolean = address.startsWith(root)

    /** Opens [address], one of this switch's own, or answers null when it names nothing. */
    suspend fun open(address: String): MediaIo? {
        laneOf(address)?.let { return it.open(address) }
        return when {
            address == playlistAddress -> playlist()
            address.startsWith(initAddress) -> initialization()
            address.startsWith(segmentAddress) -> segment(address)
            address.startsWith(textAddress) -> text(address)
            else -> null
        }
    }

    /** The audio rendition's switch that serves [address], if any. */
    private fun laneOf(address: String): HlsVariantSwitch? = lanes.firstOrNull { it.owns(address) }

    /**
     * [master], the kept master FFmpeg reads, with each moving audio rendition at its own address
     * of this switch (#859).
     */
    fun served(master: String): String {
        if (renditions.isEmpty()) return master
        return master.split('\n').joinToString("\n") { line ->
            if (!line.startsWith("#EXT-X-MEDIA:")) return@joinToString line
            val at = renditions.indexOfFirst { "URI=\"${it.written}\"" in line }
            if (at < 0) line else line.replace("URI=\"${renditions[at].written}\"", "URI=\"${lanes[at].playlistAddress}\"")
        }
    }

    /** The stream runs as the plan left them, or null for a stream of one run (#621). A snapshot: no I/O and no lock. */
    fun runs(): SourceRuns? = head.snapshot

    /** True for a rendition playlist that FFmpeg reads as the server sends it, and that is cut with the variant's (#621). */
    fun passesThrough(address: String): Boolean = address in passThrough

    /**
     * The rendition playlist at [address], one that [passesThrough], cut to the run this open serves
     * (#621). It comes from [read] unless the plan read it already.
     */
    suspend fun passThrough(address: String, read: suspend () -> MediaIo?): MediaIo? {
        plan()
        val (bytes, location) = prefetch(address) ?: fetched(address, read) ?: return null
        relist(1 + lanes.size + passThrough.indexOf(address), bytes, location)
        val text = playing?.let { windowed(bytes.decodeToString()) }
        val index = passThrough.indexOf(address)
        placed(index, text ?: bytes.decodeToString(), location)?.let { return BytesMediaIo(it.encodeToByteArray(), playlistAddress) }
        return BytesMediaIo(text?.encodeToByteArray() ?: bytes, location)
    }

    /**
     * The subtitle playlist [text] with its segments at addresses of this switch, so that their lines move with the part
     * they belong to, or null for one that needs no such step: a playlist with no discontinuity, one of sound, or one that
     * the switch does not understand.
     */
    private suspend fun placed(index: Int, text: String, location: String): String? {
        if ("#EXT-X-DISCONTINUITY" !in text) return null
        val playlist = readSwitchablePlaylist(text, location, "${textAddress}$index/init", "${textAddress}$index/") ?: return null
        if (playlist.init != null || playlist.segments.firstOrNull()?.isWebVtt() != true) return null
        lock.withLock { texts[index] = playlist }
        return playlist.served
    }

    /** The segment of a subtitle playlist that [address], one under [textAddress], stands for. Called with [lock] held. */
    private fun textSegment(address: String): HlsSegment? {
        val (index, sequence) = address.substring(textAddress.length).split('/').takeIf { it.size == 2 } ?: return null
        return texts[index.toIntOrNull()]?.at(sequence.substringBefore('.').toLongOrNull() ?: return null)
    }

    /** The WebVTT segment at [address], one under [textAddress], with its lines moved as its part is. */
    private suspend fun text(address: String): MediaIo? {
        val segment = lock.withLock { textSegment(address) } ?: return null
        if (segment.gap) return MissingSegment(segment.durationMicros)
        val shift = try {
            if (textAlone) aloneShiftOf(segment.discontinuitySequence) else shiftOfPart(segment.discontinuitySequence)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // The lines are then where the server wrote them.
            null
        }
        if (shift == null || shift == 0L) return sliceOf(segment.address, segment.offset, segment.length)
        val moved = movedWebVtt(plainOf(segment) ?: return null, shift)
        return BytesMediaIo(encryptedFor(cipherOf(segment), moved, segment.address) ?: return null, segment.address)
    }

    /**
     * How far the switch moves the times of the variant's part numbered [part], in microseconds, or null when it moves none.
     * The sound and the lines of a part are on the clock of its pictures, so they move by the same.
     */
    private suspend fun shiftOfPart(part: Long): Long? {
        var found: Pair<Loaded, HlsSegment>? = null
        var timeline: Timeline? = null
        val helds = HashMap<MapKey, Held>()
        lock.withLock {
            val first = init ?: return null
            val anchored = anchor ?: return null
            if (!layered) return null
            if (part == anchored) return 0L
            shifts[part]?.let { return it }
            found = firstOf(part) ?: return null
            timeline = Timeline(first, anchored, HashMap(shifts), lastEnd)
            helds.putAll(this.helds)
        }
        val (owner, segment) = found ?: return null
        val shift = shiftOf(owner.playlist.segments, segment, plainOf(segment) ?: return null, timeline ?: return null, helds)
        return lock.withLock { shifts.getOrPut(part) { shift } }
    }

    /**
     * How far the lines of the part numbered [part] move when nothing but them is read: from the clock of the part to where
     * the playlist has it, on the clock of the first part. Null when a part says no time that the switch can read.
     */
    private suspend fun aloneShiftOf(part: Long): Long? {
        val (first, segment) = lock.withLock {
            textShifts[part]?.let { return it }
            val playlist = (loaded[current] ?: loaded.firstNotNullOfOrNull { it } ?: return null).playlist
            (playlist.segments.firstOrNull { !it.gap } ?: return null) to (firstOf(part)?.second ?: return null)
        }
        val shift = if (first.discontinuitySequence == part) {
            0L
        } else {
            val clock = clockOf(first) ?: return null
            clock + segment.startMicros - first.startMicros - (clockOf(segment) ?: return null)
        }
        return lock.withLock { textShifts.getOrPut(part) { shift } }
    }

    /** The first segment of the part numbered [part] that the server has, with the playlist that lists it. Called with [lock] held. */
    private fun firstOf(part: Long): Pair<Loaded, HlsSegment>? =
        (sequenceOf(loaded[current]) + sequenceOf(listed) + loaded.asSequence()).firstNotNullOfOrNull { read ->
            read?.playlist?.segments?.firstOrNull { it.discontinuitySequence == part && !it.gap }?.let { read to it }
        }

    /** The first time in [segment], in microseconds on its own clock, or null when it says none that is read here. */
    private suspend fun clockOf(segment: HlsSegment): Long? {
        val map = segment.init ?: return startOf(segment)?.let(::tsClockOf)
        val tracks = (heldOf(map, HashMap()) as? Held.Tracks)?.tracks ?: return null
        return startMicros(plainOf(segment) ?: return null, tracks.firstOrNull { it.handler == "vide" } ?: tracks.firstOrNull() ?: return null)
    }

    /** The whole text at [address] from [read], with the address it came from, or null when it opens nothing. */
    private suspend fun fetched(address: String, read: suspend () -> MediaIo?): Pair<ByteArray, String>? {
        val reader = read() ?: return null
        return try {
            readPlaylist(reader, address) to (reader.location ?: address)
        } finally {
            reader.close()
        }
    }

    /** The text the plan read from [address], once, or null. */
    private suspend fun prefetch(address: String): Pair<ByteArray, String>? = head.planLock.withLock { head.prefetched.remove(address) }

    /** [text], a media playlist, cut to the run this open serves (#621). */
    private fun windowed(text: String): String = head.playing?.let { hlsWindow(text, it.parts, head.ending, head.fromStart) } ?: text

    /** Cuts a live stream again with [bytes], the newest read of the playlist in [slot] (#621). */
    private suspend fun relist(slot: Int, bytes: ByteArray, location: String) {
        if (!streaming) return
        planLock.withLock {
            if (!relisted(slot, bytes, location)) return@withLock
            if (slot == 0) {
                // FFmpeg reloads a rendition only as it reads it, and it does not read past a held
                // variant, so the plan reads the copy itself (#1022).
                for ((at, address) in sources().withIndex()) {
                    val copy = lastPart(at) ?: continue
                    if (copy >= (lastPart(0) ?: continue)) continue
                    try {
                        val (fresh, from) = fetched(address) { openAddress(address) } ?: continue
                        relisted(at, fresh, from)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        // A failed read keeps the old copy.
                    }
                }
            }
            replan()
        }
    }

    /**
     * Cuts the stream into runs before FFmpeg reads its first playlist, and picks the run to serve
     * (#621). It reads every playlist FFmpeg reads, and keeps each for that first read, so nothing
     * is read twice.
     */
    private suspend fun plan() {
        leader?.let { return it.plan() }
        if (planned) return
        planLock.withLock {
            if (planned) return
            try {
                planLocked()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // The playlists are read again as FFmpeg asks, and the stream plays whole.
            } finally {
                planned = true
            }
        }
    }

    /** The variant served now, each audio rendition for it, then each other playlist, by slot. */
    private fun sources() = listOf(addresses[current]) + lanes.map { it.addresses[current] } + passThrough

    private fun lastPart(slot: Int) = latest[slot]?.playlist?.segments?.lastOrNull()?.discontinuitySequence

    /**
     * Moves to the next lower variant while the playlist or the first header of the chosen one cannot be read, before
     * FFmpeg reads anything (#1459). With none that can, the chosen one stays, and its failure is
     * the one the open reports. Under [planLock].
     */
    private suspend fun settleFirst() {
        if (!mayStepDownAtOpen || traits.isEmpty()) return
        val chosen = target.value
        val order = listOf(chosen) + traits.indices
            .filter { it != chosen && it !in refused && traits[it].bandwidth < traits[chosen].bandwidth && traits[it].angle == traits[chosen].angle && sameKind(traits[chosen], traits[it]) }
            .filter { index -> renditions.none { it.addresses[index] == null } }
            .sortedByDescending { traits[it].bandwidth }
        for (index in order) {
            val address = addresses[index]
            val failure = try {
                val read = prefetched[address] ?: fetched(address) { openAddress(address) }
                if (read != null) {
                    if (checkHeader != null) firstHeader(read.first.decodeToString(), read.second)?.let { checkHeader(it) }
                    prefetched[address] = read
                    target.value = index
                    return
                }
                "it opened nothing"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                failure.message ?: failure.toString()
            }
            variantLeftOut(index, address, failure)
        }
    }

    private suspend fun planLocked() {
        settleFirst()
        for ((slot, address) in sources().withIndex()) {
            val (bytes, location) = prefetched[address] ?: fetched(address) { openAddress(address) } ?: return
            prefetched[address] = bytes to location
            // The variant's and each audio rendition's playlist must be understood.
            if (!relisted(slot, bytes, location) && slot <= lanes.size) return
        }
        replan()
    }

    /** Keeps [bytes], read from [location], as the newest read of the playlist in [slot]. False when it is not understood. Under [planLock]. */
    private suspend fun relisted(slot: Int, bytes: ByteArray, location: String): Boolean {
        val by = lanes.getOrNull(slot - 1) ?: this
        val playlist = readSwitchablePlaylist(bytes.decodeToString(), location, by.initAddress, by.segmentAddress) ?: return false
        // The maps are read here, so the plan itself reads nothing. One map alone needs no reading.
        val maps = playlist.segments.mapNotNull { it.init }.distinctBy(::keyOf)
        if (maps.size > 1) {
            for (map in maps) {
                if (keyOf(map) in mapsRead) continue
                mapsRead[keyOf(map)] = try {
                    heldOf(map, HashMap()).takeUnless { it is Held.Tracks && it.tracks.isEmpty() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    null
                }
            }
        }
        val firsts = playlist.segments.filter { it.init == null && !it.gap }.distinctBy { it.discontinuitySequence }
        val address = sources()[slot]
        val programs = programsRead.getOrPut(address) { HashMap() }
        // A part that left the window of a live stream is never asked about again.
        programs.keys.retainAll(firsts.mapTo(HashSet()) { it.discontinuitySequence })
        if (maps.isEmpty() && firsts.size > 1 && !firsts[0].isWebVtt()) readPrograms(firsts, programs)
        latest[slot] = PlayedPlaylist(
            playlist,
            joins = { map, base ->
                // A map that cannot be read is left to the playlist's own reading, as before runs.
                val held = mapsRead[keyOf(map)]
                val first = mapsRead[keyOf(base)]
                held == null || first == null || by.fitOf(held, first) != null
            },
            program = { segment -> if (segment.init != null) null else programs[segment.discontinuitySequence] },
        )
        val listed = latest.filterNotNull().flatMapTo(HashSet()) { one -> one.playlist.segments.mapNotNull { it.init }.map(::keyOf) }
        mapsRead.keys.retainAll(listed)
        return true
    }

    /**
     * Reads into [programs] what each part of an MPEG-TS playlist carries, from the program map of
     * the part's first segment, [firsts] (#1020). The first part alone shows whether the playlist is
     * MPEG-TS at all. The rest are read a few at a time, because an hour of catch-up television has
     * some 25 parts and the stream starts only after them (#1180). A read that failed is left out,
     * so the next read of the playlist asks again.
     */
    private suspend fun readPrograms(firsts: List<HlsSegment>, programs: MutableMap<Long, String?>) {
        suspend fun read(segment: HlsSegment) {
            try {
                programs[segment.discontinuitySequence] = programOf(segment)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Not known yet, which the plan takes for no change of codec.
            }
        }
        if (firsts[0].discontinuitySequence !in programs) read(firsts[0])
        if (programs[firsts[0].discontinuitySequence] == null) return
        val rest = firsts.filter { it.discontinuitySequence !in programs }
        // With no dispatcher to come back on, as in FFmpeg's own reads on the web, nothing may wait.
        if (rest.size < 2 || currentCoroutineContext()[ContinuationInterceptor] == null) return rest.forEach { read(it) }
        for (some in rest.chunked(PROGRAM_READS_AT_ONCE)) {
            coroutineScope { for (segment in some) launch { read(segment) } }
        }
    }

    /** Subtitles hold no program map, so their segments are never asked for one (#1180). */
    private fun HlsSegment.isWebVtt(): Boolean {
        val path = address.substringBefore('#').substringBefore('?').lowercase()
        return path.endsWith(".vtt") || path.endsWith(".webvtt")
    }

    /**
     * What the MPEG-TS [segment] carries by its program map, read from its first bytes and
     * decrypted where it is under an AES-128 key (#1020), or null when they hold none.
     */
    private suspend fun programOf(segment: HlsSegment): String? = startOf(segment)?.let { tsProgramOf(it) }

    /** The first bytes of the MPEG-TS [segment], decrypted where it is under an AES-128 key. */
    private suspend fun startOf(segment: HlsSegment): ByteArray? {
        val probe = segment.length?.let { minOf(it, TS_PROGRAM_PROBE_BYTES) } ?: TS_PROGRAM_PROBE_BYTES
        val reader = sliceOf(segment.address, segment.offset, probe) ?: return null
        val bytes = try {
            readWhole(reader, probe, segment.address)
        } finally {
            reader.close()
        }
        if (segment.key.isEmpty()) return bytes
        // CBC decrypts any whole blocks from the start, so the prefix needs no padding.
        val key = keyAt(segment.keyAddress ?: return null) ?: return null
        val blocks = bytes.copyOf(bytes.size - bytes.size % 16)
        return Aes128Cbc.decrypt(blocks, key, segment.keyIv ?: numberedIv(segment.sequence), padded = false)
    }

    /**
     * Cuts the stream from the newest read of each playlist, and picks the run to serve. The run an
     * open serves stays the same as a live stream moves on. Under [planLock].
     */
    private fun replan() {
        val lead = latest[0] ?: return
        val live = !lead.playlist.ended
        streaming = live
        val plan = planHlsRuns(latest.filterNotNull(), live)
        if (plan.apart) apart()
        val runs = plan.runs
        val was = playing
        val known = reach
        reach = runs.lastOrNull()?.parts?.last ?: known
        val run = when {
            // A run whose first part left the window goes on in the next one, and a run that left it keeps its parts.
            was != null -> runs.lastOrNull { it.parts.first <= was.parts.first } ?: runs.firstOrNull()?.takeIf { it.parts.first <= was.parts.last } ?: was
            // A playlist never marks the next discontinuity, so the stream ends before it (#1022).
            plan.unmarked -> runs.last()
            runs.size < 2 -> null
            known == null -> runs.firstOrNull { it.key == streamRun }?.also { fromStart = live } ?: if (live) runs.last() else runs[0]
            // Runs came into a live stream FFmpeg is reading, so the run it reads is served.
            else -> runs.lastOrNull { it.parts.first <= known } ?: runs[0]
        }
        // A live run ends in this open's time, from the first segment FFmpeg asked for, so its
        // segments are counted as they are listed, before they leave the window.
        val counted = run ?: runs.lastOrNull()
        val first = firstAsked
        if (live && counted != null && first != null) {
            for (segment in lead.playlist.segments) {
                if (segment.sequence < maxOf(first, heardTo + 1)) continue
                if (segment.discontinuitySequence !in counted.parts) break
                heardMicros += segment.durationMicros
                heardTo = segment.sequence
            }
        }
        run ?: return
        if (was == null) playingKey = run.key
        playing = run
        val at = runs.indexOf(run)
        ending = live && (at in 0 until runs.lastIndex || plan.unmarked)
        val endsAt = if (!live) run.durationMicros else heardMicros.takeIf { ending && first != null }
        snapshot = if (runs.size < 2 || at < 0) null else SourceRuns(runs.map { SourceRun(if (it === run) playingKey!! else it.key, it.durationMicros?.let(::Pts)) }, at, endsAt?.let(::Pts), live)
    }

    /** A window of [length] bytes from [offset] of [address], or all of it, opened at its range (#619). */
    private suspend fun sliceOf(address: String, offset: Long, length: Long?): MediaIo? {
        if (offset == 0L && length == null) return openAddress(address)
        val upstream = openAddressAt(address, offset, length) ?: return null
        return SliceMediaIo(upstream, offset, length)
    }

    /**
     * The address of the stream that [address], one of this switch's own, stands for now, for a
     * message a person reads. [address] itself when it stands for nothing.
     */
    suspend fun nameOf(address: String): String {
        laneOf(address)?.let { return it.nameOf(address) }
        return lock.withLock {
            when {
                address == playlistAddress -> addresses[current]
                address.startsWith(initAddress) -> init?.address
                address.startsWith(segmentAddress) -> sequenceOf(address)?.let(::find)?.second?.address
                address.startsWith(textAddress) -> textSegment(address)?.address
                else -> null
            } ?: address
        }
    }

    /**
     * Moves the stream to the variant at [index], or to the one the player would choose for null.
     * True when the next segment FFmpeg asks for is that variant's. False when the stream must
     * open again for it: the variants do not share their segments, their codecs or their sound
     * differ, the playlist is one this switch does not serve, the segments are MP4 in another
     * codec than H.264, HEVC, AV1 and VP9, or laid out in other tracks, or they are WebM whose
     * headers count time in different scales. The same holds for each audio rendition that moves
     * with the variant, and the new variant's group must name one for each (#859). Throws when the
     * new variant could not be read, and the stream then stays on its own (#1459).
     *
     * A choice made while another still reads its playlists starts again from where that one left the
     * stream, and the newest choice stands: an older one that finds the stream moved gives up (#1213).
     */
    suspend fun request(index: Int?): Boolean {
        val ask = asks.incrementAndGet()
        while (true) {
            move(index)?.let { return it }
            if (asks.value != ask) return false
        }
    }

    /** How many choices were asked for, so an older one knows it was replaced (#1213). */
    private val asks = atomic(0)

    /** One try of [request], or null when another move changed the stream meanwhile. */
    private suspend fun move(index: Int?): Boolean? {
        val (from, wanted) = lock.withLock {
            if (listed == null || passedThrough || frozen) return false
            val wanted = index ?: choose()
            if (wanted !in addresses.indices || wanted in refused) return false
            if (wanted == target.value) return true
            if (!sameKind(traits[target.value], traits[wanted])) return false
            // The new variant's group names no rendition for one that FFmpeg reads.
            if (renditions.any { it.addresses[wanted] == null }) return false
            target.value to wanted
        }
        // The network reads run with every lock released: the demux thread waits on a lock inside
        // FFmpeg's segment open, and a playlist and two initializations from a slow origin held it
        // for round trips at the moment the bandwidth was short (#860).
        val own = prepared(from, wanted) ?: return false
        val followers = lanes.map { lane -> lane.prepared(from, wanted) ?: return false }
        return lock.withLock {
            lanes.lockedAll {
                // Another move, or a playlist that one of them stopped serving, while the locks were free.
                if (target.value != from) return@lockedAll null
                if (!ready(own) || lanes.indices.any { !lanes[it].ready(followers[it]) }) return@lockedAll false
                moveTo(own, from, wanted)
                lanes.forEachIndexed { at, lane -> lane.moveTo(followers[at], from, wanted) }
                target.value = wanted
                true
            }
        }
    }

    /** [block] with the lock of each switch here held, taken in order, so two moves cannot cross. */
    private suspend fun List<HlsVariantSwitch>.lockedAll(at: Int = 0, block: () -> Boolean?): Boolean? =
        if (at == size) block() else this[at].lock.withLock { lockedAll(at + 1, block) }

    /**
     * What a move from one variant to another read with no lock held, for [ready] and [moveTo]: the
     * state it started from, the new playlist and how its segments are written. A move with no
     * [start] changes nothing that FFmpeg reads.
     */
    private class Move(val start: Start?, val next: Loaded?, val planned: Planned?)

    /**
     * Reads what a move from [from] to [wanted] needs, or null when this switch cannot follow it.
     * Throws when a playlist or an initialization of the new variant cannot be read (#1459).
     */
    private suspend fun prepared(from: Int, wanted: Int): Move? {
        val start = lock.withLock {
            // An audio rendition that both variants name, or whose playlist FFmpeg has not read yet,
            // has nothing to move: FFmpeg reads the new variant's when it first asks (#859).
            if (leader != null && (addresses[from] == addresses[wanted] || listed == null)) return Move(null, null, null)
            val current = listed ?: return null
            if (passedThrough || frozen) return null
            Start(current, wanted, from, init, base, HashMap(fits), HashMap(helds))
        }
        // A failed read is the caller's to hear: the stream then stays on its variant (#1459).
        val next = load(wanted) ?: return null
        if (!sameSegments(start.current.playlist, next.playlist)) return null
        val planned = if (start.current.playlist.init == null) null else planned(start, next) ?: return null
        return Move(start, next, planned)
    }

    /** True when [move] still holds. Called with [lock] held. */
    private fun ready(move: Move): Boolean {
        val start = move.start ?: return true
        val next = move.next ?: return false
        if (passedThrough || frozen) return false
        val now = listed ?: return false
        // A live reload of the same variant is routine while the playlist was read; it still has
        // to share its segments with the new one.
        return now === start.current || (now.variant == start.current.variant && sameSegments(now.playlist, next.playlist))
    }

    /** Makes [move] from [from] to [wanted]. Called with [lock] held, once [ready] said yes. */
    private fun moveTo(move: Move, from: Int, wanted: Int) {
        val start = move.start
        if (start == null) {
            if (addresses[from] == addresses[wanted]) loaded[from]?.let { loaded[wanted] = Loaded(wanted, it.playlist) }
            return
        }
        move.planned?.let(::keep)
        loaded[wanted] = move.next
    }

    /** Writes every segment as [planned] says from here on. Called with [lock] held. */
    private fun keep(planned: Planned) {
        if (base == null) base = planned.base
        for ((key, fit) in planned.fits) if (key !in fits) fits[key] = fit
        for ((key, held) in planned.helds) if (key !in helds) helds[key] = held
        rewrites = true
    }

    /** What [request] read under the lock before it went to the network. */
    private class Start(
        val current: Loaded,
        val wanted: Int,
        val from: Int,
        val init: HlsInit?,
        val base: Held?,
        val fits: Map<FitKey, Fit>,
        val helds: Map<MapKey, Held>,
    )

    /** The fits a move found, the maps it read, and the first initialization's contents, for [request] to keep. */
    private class Planned(val base: Held, val fits: Map<FitKey, Fit>, val helds: Map<MapKey, Held>)

    /**
     * Finds how the segments of [next], and of the current variant where that is not known yet,
     * are written for the first initialization, under each map they name, from what [start] read.
     * Null when one cannot be written for it. Reads the network and changes no field.
     */
    private suspend fun planned(start: Start, next: Loaded): Planned? {
        val first = start.init ?: return null
        val helds = HashMap(start.helds)
        val base = start.base?.also { helds[keyOf(first)] = it } ?: heldOf(first, helds)
        val fits = HashMap<FitKey, Fit>()
        for (loaded in listOf(start.current, next)) {
            val own = loaded.playlist.init ?: return null
            for (map in (listOf(own) + loaded.playlist.segments.mapNotNull { it.init }).distinctBy(::keyOf)) {
                val key = FitKey(loaded.variant, keyOf(map))
                if (key in start.fits || key in fits) continue
                fits[key] = fitOf(heldOf(map, helds), base) ?: return null
            }
        }
        return Planned(base, fits, helds)
    }

    /** How segments under a map that holds [held] are written for a reader that holds [base], or null when they cannot be. */
    private fun fitOf(held: Held, base: Held): Fit? = when {
        held is Held.Tracks && base is Held.Tracks -> plansFor(held.tracks, base.tracks)?.let(Fit::Plans)
        held is Held.Header && base is Held.Header -> Webm.numbersFor(held.header, base.header)?.let(Fit::Numbers)
        else -> null
    }

    /** What [map] holds, from [cache] or read into it. A map that could not be read is read again next time. */
    private suspend fun heldOf(map: HlsInit, cache: MutableMap<MapKey, Held>): Held =
        cache[keyOf(map)] ?: held(map).also { if (it !is Held.Tracks || it.tracks.isNotEmpty()) cache[keyOf(map)] = it }

    /** What the initialization [of] holds, read whole. */
    private suspend fun held(of: HlsInit): Held {
        val reader = opened(of) ?: return Held.Tracks(emptyList())
        val bytes = try {
            readWhole(reader, MAX_INIT_BYTES, of.address)
        } finally {
            reader.close()
        }
        return if (Webm.isWebm(bytes)) Held.Header(Webm.header(bytes)) else Held.Tracks(Fmp4.tracks(bytes))
    }

    /**
     * The initialization FFmpeg read first, encrypted as the playlist it read last names it, which
     * is how FFmpeg decrypts it (#866). It passes through as the server sent it when the two agree.
     */
    private suspend fun initialization(): MediaIo? {
        val (first, shown) = lock.withLock { init to listed?.playlist?.init }
        first ?: return null
        val source = cipherOf(first)
        val target = shown?.let(::cipherOf) ?: source
        if (sameCipher(source, target)) return asSent(first)
        val plain = opened(first)?.let { reader ->
            try {
                readWhole(reader, MAX_INIT_BYTES, first.address)
            } finally {
                reader.close()
            }
        } ?: return null
        return BytesMediaIo(encryptedFor(target, plain, first.address) ?: return null, first.address)
    }

    /**
     * A reader of the initialization [of] as the server sent it. A short one is asked for once: the
     * switch learns the tracks from it, FFmpeg reads it, and a quality change needs it again (#1858).
     */
    private suspend fun asSent(of: HlsInit): MediaIo? {
        val key = keyOf(of)
        initLock.withLock { inits.remove(key)?.also { inits[key] = it } }?.let { return BytesMediaIo(it, of.address) }
        val reader = sliceOf(of.address, of.offset, of.length) ?: return null
        val length = reader.size
        if (length == null || length > KEPT_INIT_BYTES) return reader
        val bytes = try {
            readWhole(reader, KEPT_INIT_BYTES, of.address)
        } finally {
            reader.close()
        }
        // A response that was cut short is not kept, so the next read asks again.
        if (bytes.size.toLong() == length) {
            initLock.withLock {
                inits[key] = bytes
                while (inits.size > KEPT_INITS) inits.remove(inits.keys.first())
            }
        }
        return BytesMediaIo(bytes, of.address)
    }

    /** A reader of the initialization [of], in plain bytes. */
    private suspend fun opened(of: HlsInit): MediaIo? {
        val reader = asSent(of) ?: return null
        if (of.key.isEmpty()) return reader
        val bytes = try {
            readWhole(reader, MAX_INIT_BYTES, of.address)
        } finally {
            reader.close()
        }
        return BytesMediaIo(decrypted(bytes, of.keyAddress, of.keyIv, of.sequence, of.address) ?: return null, of.address)
    }

    /**
     * [bytes] of [name] decrypted with the key at [address] and [iv], or with the IV that
     * [sequence] is when the tag stated none (RFC 8216, section 5.2). Null when the key cannot be read.
     */
    private suspend fun decrypted(bytes: ByteArray, address: String?, iv: ByteArray?, sequence: Long, name: String): ByteArray? {
        val key = keyAt(address ?: return null) ?: return null
        val vector = iv ?: numberedIv(sequence)
        return try {
            Aes128Cbc.decrypt(bytes, key, vector)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("$name cannot be decrypted: ${failure.message}", failure)
        }
    }

    /** [plain] encrypted for [cipher], or [plain] itself for no cipher. Null when the key cannot be read. */
    private suspend fun encryptedFor(cipher: Cipher?, plain: ByteArray, name: String): ByteArray? {
        cipher ?: return plain
        val key = keyAt(cipher.address) ?: return null
        return try {
            Aes128Cbc.encrypt(plain, key, cipher.iv)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("$name cannot be encrypted again: ${failure.message}", failure)
        }
    }

    /** The sixteen bytes of the key at [address], read once. */
    private suspend fun keyAt(address: String): ByteArray? {
        keyLock.withLock { fileKeys[address] }?.let { return it }
        val reader = openAddress(address) ?: return null
        val key = try {
            readWhole(reader, MAX_KEY_BYTES, address)
        } finally {
            reader.close()
        }
        check(key.size == 16) { "the key at $address has ${key.size} bytes, and an AES-128 key has 16" }
        keyLock.withLock { fileKeys[address] = key }
        return key
    }

    private suspend fun playlist(): MediaIo? {
        plan()
        return lock.withLock { servedPlaylist() }
    }

    /** The playlist FFmpeg reads now, cut to the run this open serves. Called with [lock] held. */
    private suspend fun servedPlaylist(): MediaIo? {
        val variant = current
        val address = addresses[variant]
        val (whole, location) = prefetch(address)?.takeUnless { passedThrough } ?: run {
            val reader = openAddress(address) ?: return null
            if (passedThrough) return reader
            fetched(address) { reader } ?: return null
        }
        head.relist(head.lanes.indexOf(this) + 1, whole, location)
        val text = windowed(whole.decodeToString())
        val bytes = if (head.playing == null) whole else text.encodeToByteArray()
        // A reload FFmpeg reads from this switch once it holds its addresses: one that gained a map
        // it cannot serve is served up to it, so the stream plays on rather than fail its reload (#621).
        val playlist = readSwitchablePlaylist(text, location, initAddress, segmentAddress, keepUpToAMap = listed != null)
            ?.let { servable(variant, it) }
        if (playlist == null) {
            val last = listed
            if (last != null) {
                // FFmpeg holds addresses of this switch once it read one playlist from it, so a
                // reload it cannot serve, one that took up a variable or another key method, gets the
                // last playlist it understood, as a reload past a second map does, and the stream
                // holds its variant until a reload reads whole again. It ended the stream before (#720).
                if (!unservedReloadSaid) {
                    unservedReloadSaid = true
                    io.github.yuroyami.kiteplayer.KiteLog.log(
                        "kiteplayer-hls",
                        "a reload of $address is one the variant switch cannot serve; the last playlist it read is served until one reads whole",
                    )
                }
                frozen = true
                return BytesMediaIo(last.playlist.served.encodeToByteArray(), playlistAddress)
            }
            passedThrough = true
            return BytesMediaIo(bytes, location)
        }
        val read = Loaded(variant, playlist)
        loaded[variant] = read
        listed = read
        if (init == null) init = playlist.init
        // Moves wait while the playlist goes past a map the switch cannot serve, and resume once
        // a reload reads whole again, the map gone from the window.
        frozen = playlist.truncated
        return BytesMediaIo(playlist.served.encodeToByteArray(), playlistAddress)
    }

    /**
     * [playlist] of [variant] as the switch can serve it: whole, or up to the first later map whose
     * segments cannot be written for the first map, such as one in another codec (#621). Null when
     * that leaves no segment. Reads each map once, under the lock, as [playlist] itself is read.
     */
    private suspend fun servable(variant: Int, playlist: HlsMediaPlaylist): HlsMediaPlaylist? {
        val first = init ?: playlist.init ?: return playlist
        for ((index, segment) in playlist.segments.withIndex()) {
            val map = segment.init ?: continue
            if (map.sameBytes(first)) continue
            layered = true
            val key = FitKey(variant, keyOf(map))
            if (key in fits) continue
            val fit = try {
                val held = base ?: heldOf(first, helds).also { base = it }
                fitOf(heldOf(map, helds), held)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                null
            }
            if (fit != null) {
                fits[key] = fit
                continue
            }
            // A playlist that starts under such a map leaves nothing to serve.
            if (index == 0) return null
            // A stream that has ended ends there, and what it leaves out is told once (#1016). With
            // stream runs this happens only when the playlists disagree on where a run starts (#621).
            if (playlist.ended && !leftOutTold) {
                leftOutTold = true
                leftOut(
                    segment.address,
                    "the stream ends at ${segment.startMicros / 1_000_000.0} s, where a part starts whose " +
                        "EXT-X-MAP cannot follow the stream's first one, so the rest of the stream is left out",
                )
            }
            return playlist.upTo(index)
        }
        return playlist
    }

    /** Reads the playlist of [variant], or null when it is not one this switch serves. */
    private suspend fun load(variant: Int): Loaded? {
        val address = addresses[variant]
        val reader = openAddress(address) ?: return null
        val playlist = try {
            readSwitchablePlaylist(windowed(readPlaylist(reader, address).decodeToString()), reader.location ?: address, initAddress, segmentAddress)
        } finally {
            reader.close()
        }
        return playlist?.let { Loaded(variant, it) }
    }

    /** What [segment] read under the lock about the segment FFmpeg asked for, before any network read. */
    private class Asked(
        val owner: Loaded,
        val segment: HlsSegment,
        /** The map the segment is under. */
        val map: HlsInit?,
        /** Whether the segment is written for the first map, and how, when that is known already. */
        val written: Boolean,
        val fit: Fit?,
        /** Whether the segment's part moves its times (#621). */
        val moves: Boolean,
        /** How the segment's own bytes are encrypted, or null for not at all. */
        val source: Cipher?,
        /** How FFmpeg decrypts the bytes it is given, from the playlist it read last (#866). */
        val target: Cipher?,
        /** Whether the segment is read whole even when it is served as it is, to learn where it ends. */
        val whole: Boolean,
        val base: Held?,
        val helds: Map<MapKey, Held>,
        val timeline: Timeline?,
    )

    /** What places a part on the playlist's timeline: the first map, the part that keeps its times, the moves known and the last end served. */
    private class Timeline(val first: HlsInit, val anchor: Long, val shifts: Map<Long, Long>, val lastEnd: Pair<Long, Long>?)

    private suspend fun segment(address: String): MediaIo? {
        val sequence = sequenceOf(address) ?: return null
        val asked = lock.withLock {
            val variant = current
            val found = loaded[variant]?.let { read -> read.playlist.at(sequence)?.let { read to it } }
                // A live variant that had not listed the segment yet when the stream moved to it.
                ?: reloaded(variant)?.let { read -> read.playlist.at(sequence)?.let { read to it } }
                ?: find(sequence)
                ?: return null
            // The first segment of a live open dates the end of its run, from the next reload on (#621).
            if (leader == null && firstAsked == null) firstAsked = sequence
            // A segment that the stream marks as missing comes from another variant that has it (#1708).
            val standIn = if (found.second.gap) standIn(found.first, found.second) ?: return MissingSegment(found.second.durationMicros) else null
            val owner = standIn?.first ?: found.first
            val segment = standIn?.second ?: found.second
            val map = segment.init ?: owner.playlist.init
            val first = init
            // A sound that is read later than the picture is on the picture's timeline all the same.
            val anchored = anchor ?: (leader?.anchor ?: segment.discontinuitySequence).also { anchor = it }
            // Each part but the first served moves its times once the stream has had a second map (#621).
            val moves = layered && first != null && segment.discontinuitySequence != anchored
            Asked(
                owner = owner,
                segment = segment,
                map = map,
                written = rewrites || moves || (map != null && first != null && !map.sameBytes(first)),
                fit = map?.let { fits[FitKey(if (standIn == null) variant else owner.variant, keyOf(it))] },
                moves = moves,
                source = cipherOf(segment),
                // The segment as the playlist FFmpeg read last lists it, whose key FFmpeg holds.
                target = (listed?.playlist?.at(sequence) ?: segment).let(::cipherOf),
                whole = layered && first != null,
                base = base,
                helds = HashMap(helds),
                timeline = first?.let { Timeline(it, anchored, HashMap(shifts), lastEnd) },
            )
        }
        val segment = asked.segment
        val variant = asked.owner.variant
        val read = HashMap(asked.helds)
        // A map that no playlist read checked yet, or the first map of a variant that never moved.
        val fit = if (!asked.written) {
            null
        } else {
            asked.fit ?: run {
                val first = asked.timeline?.first ?: return null
                fitOf(heldOf(asked.map ?: return null, read), asked.base ?: heldOf(first, read))
            } ?: return null
        }
        // Clusters whose track numbers are the first header's own are served as they are.
        val renumbered = (fit as? Fit.Numbers)?.numbers?.takeIf { map -> map.any { it.key != it.value } }
        val reader = sliceOf(segment.address, segment.offset, segment.length) ?: return null
        // A segment that is still being written is written again fragment by fragment, or the stream
        // would wait for its end and lose the delay it holds (#1406). Where it ends is then not known
        // here, and a later part that moves its times reads it for that.
        if (fit is Fit.Plans && !asked.moves && asked.source == null && asked.target == null &&
            StandInLatency.of(asked.owner.playlist.served)?.arriving == true
        ) {
            val joined = lock.withLock {
                val map = asked.map
                for ((key, held) in read) if (key !in helds) helds[key] = held
                if (map != null && FitKey(variant, keyOf(map)) !in fits) fits[FitKey(variant, keyOf(map))] = fit
                (written != (sequence - 1 to addresses[variant]) || segment.discontinuity).also { written = sequence to addresses[variant] }
            }
            val arriving = Fmp4Rewrite.Arriving(fit.plans.map { Fmp4Rewrite.Plan(it.source, it.target, 0L, it.endMicros, joined) })
            val own = protectedTracks(asked.map, read)
            return ArrivingFragments(reader, if (own == null || keys == null) arriving::rewrite else { bytes -> arriving.rewrite(keys.plainNow(bytes, own)) })
        }
        // Bytes FFmpeg can decrypt as they are pass through untouched, unless they are written again (#866).
        val asTheyCame = fit !is Fit.Plans && renumbered == null && sameCipher(asked.source, asked.target)
        if (asTheyCame && !asked.whole) return reader
        val bytes = try {
            readWhole(reader, MAX_SEGMENT_BYTES, segment.address)
        } finally {
            reader.close()
        }
        val plain = asked.source?.let { decrypted(bytes, it.address, it.iv, segment.sequence, segment.address) ?: return null } ?: bytes
        val timeline = asked.timeline
        val own = if (timeline != null && asked.whole) trackOf(segment, timeline.first, read) else null
        val shift = if (fit is Fit.Plans && asked.moves && timeline != null) {
            // The sound of a part keeps its place beside the pictures of it.
            leader?.shiftOfPart(segment.discontinuitySequence) ?: shiftOf(asked.owner.playlist.segments, segment, plain, timeline, read)
        } else {
            0L
        }
        val end = own?.let { endMicros(plain, it) }
        val joined = lock.withLock {
            if (asked.moves && segment.discontinuitySequence !in shifts) shifts[segment.discontinuitySequence] = shift
            for ((key, held) in read) if (key !in helds) helds[key] = held
            val map = asked.map
            if (fit != null && map != null && FitKey(variant, keyOf(map)) !in fits) fits[FitKey(variant, keyOf(map))] = fit
            if (end != null) lastEnd = sequence to end + shift
            // Anything but the segment after the last one written, of the same playlist, is a join,
            // and so is the first segment of a part.
            (written != (sequence - 1 to addresses[variant]) || segment.discontinuity).also {
                written = if (fit is Fit.Plans) sequence to addresses[variant] else null
            }
        }
        val served = when {
            asTheyCame -> return BytesMediaIo(bytes, segment.address)
            // FFmpeg holds the key of the first map alone, so the samples of another one go to it plain (#1514).
            fit is Fit.Plans -> Fmp4Rewrite.rewrite(protectedTracks(asked.map, read)?.let { keys?.plain(plain, it) } ?: plain, fit.plans.map { Fmp4Rewrite.Plan(it.source, it.target, shift, it.endMicros, joined) })
            renumbered != null -> Webm.retrack(plain, renumbered)
            else -> plain
        }
        return BytesMediaIo(encryptedFor(asked.target, served, segment.address) ?: return null, segment.address)
    }

    /**
     * The segment that stands in for [missing], which the playlist [read] marks as missing: the same one
     * of the nearest variant that has it and that a move could take, the lower ones first (#1708). Null
     * when no variant has it. Called with [lock] held.
     */
    private suspend fun standIn(read: Loaded, missing: HlsSegment): Pair<Loaded, HlsSegment>? {
        val own = traits.getOrNull(read.variant) ?: return null
        val others = traits.indices
            .filter { it != read.variant && it !in head.refused && addresses[it] != addresses[read.variant] && traits[it].angle == own.angle && sameKind(own, traits[it]) }
            .sortedWith(compareBy({ traits[it].bandwidth > own.bandwidth }, { abs(traits[it].bandwidth - own.bandwidth) }))
        for (other in others) {
            val found = try {
                val next = loaded[other]?.takeIf { it.playlist.at(missing.sequence) != null } ?: load(other)?.also { loaded[other] = it }
                next?.takeIf { it.playlist.at(missing.sequence)?.gap == false && takes(read, it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                null
            }
            if (found != null) return found to found.playlist.at(missing.sequence)!!
        }
        return null
    }

    /** Whether a reader of [read] takes the segments of [next] too, which are then written for it from here on, as after a move. */
    private suspend fun takes(read: Loaded, next: Loaded): Boolean {
        if (!sameSegments(read.playlist, next.playlist)) return false
        if (read.playlist.init == null) return true
        val planned = planned(Start(read, next.variant, read.variant, init, base, HashMap(fits), HashMap(helds)), next) ?: return false
        keep(planned)
        return true
    }

    /**
     * How far the part of [segment] moves its times, in microseconds, so that it starts where the
     * part before it ends as served (#621). The part's first segment and the one before it come
     * from [segments], the playlist that lists [segment], whose own plain bytes are [plain]. Zero
     * when the playlist no longer lists both.
     */
    private suspend fun shiftOf(
        segments: List<HlsSegment>,
        segment: HlsSegment,
        plain: ByteArray,
        timeline: Timeline,
        helds: MutableMap<MapKey, Held>,
        depth: Int = 0,
    ): Long {
        val part = segment.discontinuitySequence
        if (part == timeline.anchor) return 0L
        timeline.shifts[part]?.let { return it }
        var at = segments.indexOfFirst { it.sequence == segment.sequence }
        while (at > 0 && segments[at - 1].discontinuitySequence == part) at--
        if (at <= 0 || depth > MAX_PARTS_BACK) return 0L
        // The segments marked as missing hold nothing to read a time from, only their length (#1708).
        var after = at
        while (segments[after].gap && after < segments.lastIndex) after++
        var last = at - 1
        while (segments[last].gap && last > 0) last--
        val first = segments[after]
        val before = segments[last]
        if (first.gap || before.gap || before.discontinuitySequence > part || first.discontinuitySequence != part) return 0L
        val missing = (last + 1 until after).sumOf { segments[it].durationMicros }
        val firstBytes = if (first.sequence == segment.sequence) plain else plainOf(first) ?: return 0L
        val start = startMicros(firstBytes, trackOf(first, timeline.first, helds) ?: return 0L) ?: return 0L
        val end = timeline.lastEnd?.takeIf { it.first == before.sequence }?.second ?: run {
            val bytes = plainOf(before) ?: return 0L
            val moved = shiftOf(segments, before, bytes, timeline, helds, depth + 1)
            (endMicros(bytes, trackOf(before, timeline.first, helds) ?: return 0L) ?: return 0L) + moved
        }
        return end + missing - start
    }

    /** The tracks of [map] when any of them is protected, or null. */
    private suspend fun protectedTracks(map: HlsInit?, helds: MutableMap<MapKey, Held>): List<Fmp4.Track>? =
        map?.takeIf { keys != null }?.let { heldOf(it, helds) as? Held.Tracks }?.tracks?.takeIf { tracks -> tracks.any { track -> track.protections.any { it != null } } }

    /** The track that places [segment] in time: the picture track of its map, else its first track. */
    private suspend fun trackOf(segment: HlsSegment, first: HlsInit, helds: MutableMap<MapKey, Held>): Fmp4.Track? {
        val tracks = (heldOf(segment.init ?: first, helds) as? Held.Tracks)?.tracks ?: return null
        return tracks.firstOrNull { it.handler == "vide" } ?: tracks.firstOrNull()
    }

    /** The plain bytes of [segment], decrypted as the switch decrypts a segment under a map. */
    private suspend fun plainOf(segment: HlsSegment): ByteArray? {
        val reader = sliceOf(segment.address, segment.offset, segment.length) ?: return null
        val bytes = try {
            readWhole(reader, MAX_SEGMENT_BYTES, segment.address)
        } finally {
            reader.close()
        }
        if (segment.key.isEmpty()) return bytes
        return decrypted(bytes, segment.keyAddress, segment.keyIv, segment.sequence, segment.address)
    }

    /** The playlist of [variant] read again, kept as its newest, or null when it cannot be read now. */
    private suspend fun reloaded(variant: Int): Loaded? {
        // An ended playlist never lists more than it did.
        if (loaded[variant]?.playlist?.ended == true) return null
        val read = try {
            load(variant)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            null
        }
        return read?.also { loaded[variant] = it }
    }

    private fun sequenceOf(address: String): Long? = address.substring(segmentAddress.length).substringBefore('.').toLongOrNull()

    /** The segment [sequence] of the variant that plays, else of the playlist FFmpeg read it in, with the playlist that lists it. */
    private fun find(sequence: Long): Pair<Loaded, HlsSegment>? =
        (sequenceOf(loaded[current]) + sequenceOf(listed) + loaded.asSequence())
            .firstNotNullOfOrNull { read -> read?.playlist?.at(sequence)?.let { read to it } }

    /**
     * How a segment or an initialization is encrypted: the address of its key and its IV, which is
     * the IV its key line states or else its sequence number (RFC 8216, section 5.2).
     */
    private class Cipher(val address: String, val iv: ByteArray)

    private fun cipherOf(segment: HlsSegment): Cipher? =
        segment.keyAddress?.let { Cipher(it, segment.keyIv ?: numberedIv(segment.sequence)) }

    private fun cipherOf(init: HlsInit): Cipher? = init.keyAddress?.let { Cipher(it, init.keyIv ?: numberedIv(init.sequence)) }

    /** True when bytes encrypted as [a] decrypt as [b], or when neither is encrypted. */
    private fun sameCipher(a: Cipher?, b: Cipher?): Boolean =
        if (a == null || b == null) a == null && b == null else a.address == b.address && a.iv.contentEquals(b.iv)

    companion object {
        private val MPEGTS_OF_MAP = Regex("(X-TIMESTAMP-MAP=[^\\r\\n]*MPEGTS:)([0-9]+)")

        /**
         * The WebVTT segment [bytes] with its lines [shift] microseconds later, by the MPEG-TS time its header names, which
         * counts in 33 bits. A header with none says that its times are those of the stream.
         */
        internal fun movedWebVtt(bytes: ByteArray, shift: Long): ByteArray {
            val text = bytes.decodeToString()
            val ticks = shift * 9 / 100
            fun around(time: Long) = time.mod(1L shl 33)
            val named = MPEGTS_OF_MAP.find(text)
            val moved = if (named != null) {
                val time = named.groupValues[2].toLongOrNull() ?: return bytes
                text.replaceRange(named.range, named.groupValues[1] + around(time + ticks))
            } else {
                val end = text.indexOf('\n')
                if (end < 0 || !text.removePrefix("\uFEFF").startsWith("WEBVTT")) return bytes
                text.substring(0, end + 1) + "X-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:${around(ticks)}\n" + text.substring(end + 1)
            }
            return moved.encodeToByteArray()
        }

        /** A host no server has: RFC 2606 keeps `.invalid` out of the DNS. */
        const val ROOT: String = "https://kite-hls.invalid/"
        const val PLAYLIST: String = "${ROOT}variant.m3u8"
        const val SEGMENT: String = "${ROOT}segment/"
        const val INIT: String = "${ROOT}init"

        /**
         * True when a decoder that plays [from] can take [to] in band: both have a picture or
         * neither, in the same range and codec, and both take their sound from the same place.
         */
        fun sameKind(from: HlsVariant, to: HlsVariant): Boolean =
            from.audioOnly == to.audioOnly && from.hdr == to.hdr && from.dolbyVisionOnly == to.dolbyVisionOnly &&
                from.videoLayout == to.videoLayout &&
                from.videoCodec == to.videoCodec && (from.attributes["AUDIO"] == null) == (to.attributes["AUDIO"] == null)

        /**
         * How segments with the tracks [own] are written for a reader that holds [base]: each
         * picture and sound track for the one of its kind at the same place. Null when the two
         * hold other kinds of track, or a different number of one kind, or a pair that a decoder
         * cannot take in band. Protection counts for nothing here, because the samples are plain
         * before they are written.
         */
        fun plansFor(own: List<Fmp4.Track>, base: List<Fmp4.Track>): List<Fmp4Rewrite.Plan>? {
            if (base.isEmpty() || own.size != base.size) return null
            if ((own + base).any { it.handler != "vide" && it.handler != "soun" }) return null
            val out = ArrayList<Fmp4Rewrite.Plan>()
            for (kind in listOf("vide", "soun")) {
                val from = own.filter { it.handler == kind }
                val to = base.filter { it.handler == kind }
                if (from.size != to.size) return null
                for (i in from.indices) {
                    val source = from[i].unprotected()
                    val target = to[i].unprotected()
                    if (!Fmp4Rewrite.joins(source, target)) return null
                    // A decoder takes another picture size from parameter sets written in band, which
                    // H.264 and HEVC have, or from a key frame that states it, as in AV1 and VP9.
                    if (kind == "vide" && Fmp4Rewrite.inBandParameterSets(source, target) == null &&
                        !Fmp4Rewrite.describedByKeyFrames(source, target)
                    ) return null
                    out += Fmp4Rewrite.Plan(source, to[i], shiftMicros = 0, endMicros = null)
                }
            }
            // The order of the first initialization's tracks, which is the order its fragments had.
            return out.sortedBy { plan -> base.indexOf(plan.target) }
        }

        /** The most an initialization may hold. One is a few kilobytes. */
        private const val MAX_INIT_BYTES: Long = 4L shl 20

        /** An initialization longer than this is passed on as it arrives and not kept. Most are a kilobyte. */
        private const val KEPT_INIT_BYTES: Long = 256L shl 10
        private const val KEPT_INITS = 16

        /** A key is sixteen bytes. */
        private const val MAX_KEY_BYTES: Long = 16

        /** The most one segment may hold to be written again, as much as the DASH path reads. */
        private const val MAX_SEGMENT_BYTES: Long = 64L shl 20

        /** How many parts back a part's move is looked for, after a seek past parts never served. */
        private const val MAX_PARTS_BACK: Int = 16

        /**
         * Where the first sample of [segment] in [track] shows, in microseconds, as FFmpeg's MP4
         * reader places it: its decode time and composition offset, less the edit list's offset.
         */
        private fun startMicros(segment: ByteArray, track: Fmp4.Track): Long? =
            Fmp4.samples(segment, track).minOfOrNull { it.decodeTime + it.compositionOffset }
                ?.let { Fmp4Rewrite.micros(it - track.timeOffset, track.timescale) }

        /** Where the last sample of [segment] in [track] stops showing, in microseconds, placed as [startMicros] places one. */
        private fun endMicros(segment: ByteArray, track: Fmp4.Track): Long? =
            Fmp4.samples(segment, track).maxOfOrNull { it.decodeTime + it.compositionOffset + it.duration }
                ?.let { Fmp4Rewrite.micros(it - track.timeOffset, track.timescale) }
    }
}

/** All of [reader], or a failure when it holds more than [limit] bytes. [name] is for the message. */
internal suspend fun readWhole(reader: MediaIo, limit: Long, name: String): ByteArray {
    val declared = reader.size
    require(declared == null || declared <= limit) { "$name holds $declared bytes, and at most $limit are read whole" }
    // One byte more than a declared size, so the end shows without a copy.
    var bytes = ByteArray(if (declared != null) declared.toInt() + 1 else 64 shl 10)
    var filled = 0
    while (true) {
        if (filled == bytes.size) {
            require(filled <= limit) { "$name holds more than $limit bytes, and at most that many are read whole" }
            bytes = bytes.copyOf(minOf(bytes.size.toLong() * 2, limit + 1).toInt())
        }
        val count = reader.read(bytes, filled, bytes.size - filled)
        when {
            count < 0 -> break
            // Nothing yet, and more may come.
            count == 0 -> delay(1)
            else -> filled += count
        }
    }
    require(filled <= limit) { "$name holds more than $limit bytes, and at most that many are read whole" }
    return bytes.copyOf(filled)
}

/** Moves [opened] to [offset], and closes it when the seek fails, so a failed open leaks no reader. */
private suspend fun seekOrClose(opened: MediaIo, offset: Long) {
    try {
        opened.seek(offset)
    } catch (failure: Throwable) {
        opened.close()
        throw failure
    }
}

/** A window of [upstream], already at [offset]. Closing it closes [upstream]. */
private class SliceMediaIo(private val upstream: MediaIo, private val offset: Long, private val length: Long?) : MediaIo {
    private var position = 0L
    override val size: Long? get() = length ?: upstream.size?.let { (it - offset).coerceAtLeast(0) }
    override val seekable: Boolean get() = upstream.seekable
    override val location: String? get() = upstream.location
    override val contentType: String? get() = upstream.contentType

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        val left = this.length?.let { it - position }
        if (left != null && left <= 0) return -1
        val count = upstream.read(into, offset, if (left == null) length else minOf(length.toLong(), left).toInt())
        if (count > 0) position += count
        return count
    }

    override suspend fun seek(position: Long) {
        upstream.seek(offset + position)
        this.position = position
    }

    override fun networkBitsPerSecond(): Long? = upstream.networkBitsPerSecond()

    override fun close() = upstream.close()
}

/** Bytes already in memory, which say they came from [location]. */
internal class BytesMediaIo(private val bytes: ByteArray, override val location: String?) : MediaIo {
    private var position = 0
    override val size: Long get() = bytes.size.toLong()
    override val seekable: Boolean get() = true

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

    override fun close() = Unit
}

/** The IV of a key line that states none: the media sequence number, as RFC 8216, section 5.2, sets it. */
private fun numberedIv(sequence: Long): ByteArray = ByteArray(16) { if (it < 8) 0 else (sequence ushr (8 * (15 - it))).toByte() }

/** Stands for a segment of [durationMicros] that the stream marks as missing: no bytes, so FFmpeg goes on to the next one (#1708). */
internal class MissingSegment(val durationMicros: Long) : MediaIo {
    override val size: Long get() = 0
    override val seekable: Boolean get() = true
    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = if (length == 0) 0 else -1
    override suspend fun seek(position: Long) = Unit
    override fun close() = Unit
}
