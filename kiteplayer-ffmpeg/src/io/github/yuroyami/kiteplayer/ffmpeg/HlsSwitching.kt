package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.webm.Webm
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * A segment can only be written again from its plain bytes. So the switch decrypts the AES-128
 * segments of an MP4 stream itself, from the first one, and shows FFmpeg a playlist with no key.
 * FFmpeg still decrypts MPEG-TS segments, which are never written again.
 */

/** One segment of a media playlist: where its bytes are, when it plays, and what must match to stand in for another. */
internal class HlsSegment(
    val sequence: Long,
    val address: String,
    /** Where the segment starts in [address], which is not zero for a byte range. */
    val offset: Long,
    /** How many bytes the segment has, or null for all of [address]. */
    val length: Long?,
    val durationMicros: Long,
    /** The time from the playlist's first segment to this one. */
    val startMicros: Long,
    val dateMicros: Long?,
    val discontinuity: Boolean,
    /** The `EXT-X-KEY` attributes that decrypt the segment, its address resolved, or empty for none. */
    val key: String,
    /** Where the key of [key] is, and its IV when the tag states one. */
    val keyAddress: String? = null,
    val keyIv: ByteArray? = null,
    /** The `EXT-X-MAP` before the segment, or null for a playlist with none (#621). */
    val init: HlsInit? = null,
    /** The discontinuity sequence number of RFC 8216, section 6.2.1, which numbers the parts between discontinuities. */
    val discontinuitySequence: Long = 0,
)

/**
 * The initialization a playlist's `EXT-X-MAP` names. [key], [keyAddress] and [keyIv] are those of
 * the `EXT-X-KEY` before the tag, as in [HlsSegment], and [sequence] is the number of the segment
 * after it, which is the IV of a key that states none.
 */
internal class HlsInit(
    val address: String,
    val offset: Long,
    val length: Long?,
    val key: String = "",
    val keyAddress: String? = null,
    val keyIv: ByteArray? = null,
    val sequence: Long = 0,
) {
    /** True when [other] names the same bytes. */
    fun sameBytes(other: HlsInit): Boolean = address == other.address && offset == other.offset && length == other.length
}

/** A media playlist the variant switch understands, and the text FFmpeg reads in its place. */
internal class HlsMediaPlaylist(
    val segments: List<HlsSegment>,
    /** The first `EXT-X-MAP`, the one FFmpeg is shown. Each segment names its own in [HlsSegment.init]. */
    val init: HlsInit?,
    val ended: Boolean,
    /** The playlist with every segment at an address of the switch, see [HlsVariantSwitch]. */
    val served: String,
    /**
     * True when the playlist went on past what the switch understands, an `EXT-X-MAP` after a
     * segment with none, or one the switch cannot write segments for, and this holds only the
     * segments before it (#621).
     */
    val truncated: Boolean = false,
    /** The served text up to each later `EXT-X-MAP`, by the index of the segment after it. */
    private val cuts: Map<Int, String> = emptyMap(),
) {
    fun at(sequence: Long): HlsSegment? {
        val first = segments.firstOrNull()?.sequence ?: return null
        return segments.getOrNull((sequence - first).toInt())?.takeIf { it.sequence == sequence }
    }

    /**
     * This playlist up to the segment at [index], which a later `EXT-X-MAP` starts (#621). A live
     * playlist is served as one that goes on past it. A playlist that has ended keeps its end, so
     * the stream ends at the cut and can still seek (#1016). Null when no map starts that segment.
     */
    fun upTo(index: Int): HlsMediaPlaylist? =
        cuts[index]?.let { cut ->
            val served = if (ended) cut.trimEnd('\n') + "\n#EXT-X-ENDLIST\n" else cut
            HlsMediaPlaylist(segments.subList(0, index).toList(), init, ended = ended, served = served, truncated = true)
        }
}

/**
 * Reads the media playlist [text], whose addresses resolve against [base], or answers null when
 * it is no media playlist or uses something the switch does not serve: variables (`EXT-X-DEFINE`
 * or a `{$name}`), a segment before the first `EXT-X-MAP`, or a key method other than AES-128. Such
 * a playlist reaches FFmpeg as the server sent it, and a variant change opens the stream again.
 * With [keepUpToAMap], a playlist that only goes on past an `EXT-X-MAP` after segments with none
 * is read up to it instead, and marked [HlsMediaPlaylist.truncated].
 *
 * Each `EXT-X-MAP` applies to the segments after it, up to the next one (RFC 8216, section
 * 4.3.2.5), as an inserted advertisement writes one after a discontinuity (#621). The served text
 * names only the first, because FFmpeg's MP4 reader keeps the first `moov` it reads.
 *
 * The served text of a playlist with an `EXT-X-MAP` names no key: the switch decrypts those
 * segments itself, because it must hold their plain bytes to write them again (#565).
 */
internal fun readSwitchablePlaylist(text: String, base: String, keepUpToAMap: Boolean = false): HlsMediaPlaylist? {
    // A variable may come from the master or the address, which only FFmpeg puts in.
    if ("{$" in text) return null
    var started = false
    var sequence = 0L
    var duration = 0L
    var date: Long? = null
    var carried: Long? = null
    var discontinuity = false
    var ended = false
    var key = ""
    var keyAddress: String? = null
    var keyIv: ByteArray? = null
    var init: HlsInit? = null
    // The map of the segments read now, and the discontinuity sequence number of the next one.
    var map: HlsInit? = null
    var part = 0L
    var range: Pair<Long, Long?>? = null
    var start = 0L
    // Where the last byte range of each address ended, for a range that states no offset.
    val rangeEnds = HashMap<String, Long>()
    val segments = ArrayList<HlsSegment>()
    val served = StringBuilder(text.length + 256)
    val cuts = HashMap<Int, String>()
    var truncated = false
    for (raw in text.removePrefix("﻿").lineSequence()) {
        val line = raw.trim()
        if (!started) {
            if (line.isEmpty()) continue
            if (!line.startsWith("#EXTM3U")) return null
            started = true
            served.append(line).append('\n')
            continue
        }
        when {
            line.isEmpty() -> Unit
            line.startsWith("#EXT-X-STREAM-INF") || line.startsWith("#EXT-X-DEFINE") -> return null
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                if (segments.isNotEmpty()) return null
                sequence = line.substringAfter(':').trim().toLongOrNull() ?: return null
                served.append(line).append('\n')
            }
            line.startsWith("#EXTINF:") -> {
                val seconds = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                duration = seconds?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1_000_000).toLong() } ?: return null
                served.append(line).append('\n')
            }
            line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> {
                date = parseProgramDateTimeMicros(line.substringAfter(':'))
                served.append(line).append('\n')
            }
            line.startsWith("#EXT-X-BYTERANGE:") -> range = parseByteRange(line.substringAfter(':')) ?: return null
            line.startsWith("#EXT-X-KEY:") -> {
                val attributes = parseHlsAttributes(line.substringAfter(':'))
                val method = attributes["METHOD"]
                if (method != "NONE" && method != "AES-128") return null
                // A key of another format is for a DRM system, which reaches FFmpeg as written, to be refused (#624).
                if (method != "NONE" && !(attributes["KEYFORMAT"] ?: "identity").equals("identity", ignoreCase = true)) return null
                val uri = attributes["URI"]?.let { Playlists.resolve(base, it) }
                key = if (method == "NONE") "" else (attributes - "URI").entries.joinToString(",") { "${it.key}=${it.value}" } + ",URI=$uri"
                keyAddress = uri.takeIf { method != "NONE" }
                keyIv = attributes["IV"].takeIf { method != "NONE" }?.let { parseIv(it) ?: return null }
                // Marked, so that the line can be left out once the playlist shows an `EXT-X-MAP`.
                served.append(KEY_MARK).append(if (uri == null) line else withUri(line, uri)).append('\n')
            }
            line.startsWith("#EXT-X-MAP:") -> {
                if (init == null && segments.isNotEmpty()) {
                    // A map after segments with none: the segments before it are what the switch can still serve.
                    if (!keepUpToAMap) return null
                    truncated = true
                    break
                }
                val attributes = parseHlsAttributes(line.substringAfter(':'))
                val address = Playlists.resolve(base, attributes["URI"] ?: return null)
                val bytes = attributes["BYTERANGE"]?.let { parseByteRange(it) ?: return null }
                map = HlsInit(address, bytes?.second ?: 0L, bytes?.first, key, keyAddress, keyIv, sequence)
                if (init == null) {
                    init = map
                    served.append("#EXT-X-MAP:URI=\"").append(HlsVariantSwitch.INIT).append(extensionOf(address)).append("\"\n")
                } else {
                    // A later map, as an inserted advertisement brings (#621), is not shown to FFmpeg.
                    cuts[segments.size] = served.toString()
                }
            }
            line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE:") -> {
                if (segments.isNotEmpty()) return null
                part = line.substringAfter(':').trim().toLongOrNull() ?: return null
                served.append(line).append('\n')
            }
            line == "#EXT-X-DISCONTINUITY" -> {
                discontinuity = true
                // The tag's number is the first segment's own, so only a later discontinuity counts.
                if (segments.isNotEmpty()) part++
                served.append(line).append('\n')
            }
            line == "#EXT-X-ENDLIST" -> {
                ended = true
                served.append(line).append('\n')
            }
            line.startsWith("#") -> served.append(line).append('\n')
            else -> {
                val address = Playlists.resolve(base, line)
                val bytes = range
                val offset = if (bytes == null) 0L else bytes.second ?: rangeEnds[address] ?: 0L
                if (bytes != null) rangeEnds[address] = offset + bytes.first
                val ownDate = date ?: carried.takeIf { !discontinuity }
                segments += HlsSegment(sequence, address, offset, bytes?.first, duration, start, ownDate, discontinuity, key, keyAddress, keyIv, map, part)
                served.append(HlsVariantSwitch.SEGMENT).append(sequence).append(extensionOf(address)).append('\n')
                carried = ownDate?.plus(duration)
                start += duration
                sequence++
                duration = 0L
                date = null
                discontinuity = false
                range = null
            }
        }
    }
    if (!started) return null
    fun shown(text: String) = if (init == null) {
        text.replace(KEY_MARK.toString(), "")
    } else {
        text.lineSequence().filter { !it.startsWith(KEY_MARK) }.joinToString("\n")
    }
    return HlsMediaPlaylist(
        segments, init, if (truncated) false else ended, shown(served.toString()), truncated,
        cuts.mapValues { (_, text) -> shown(text) },
    )
}

/** Starts an `EXT-X-KEY` line while a playlist is read. No playlist line holds it. */
private const val KEY_MARK = '\u0000'

/** The sixteen bytes of an `IV` attribute, `0x` and up to 32 hexadecimal digits of one number, or null for anything else. */
private fun parseIv(value: String): ByteArray? {
    if (!value.startsWith("0x", ignoreCase = true) || value.length !in 3..34) return null
    val digits = value.substring(2).padStart(32, '0')
    if (digits.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
    return ByteArray(16) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

/** `n[@o]` of an `EXT-X-BYTERANGE`: the length, and the offset when it is stated. */
private fun parseByteRange(value: String): Pair<Long, Long?>? {
    val length = value.substringBefore('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null
    if ('@' !in value) return length to null
    val offset = value.substringAfter('@').trim().toLongOrNull()?.takeIf { it >= 0 } ?: return null
    return length to offset
}

/** [line], an `EXT-X-KEY` tag, with its address written as [uri]. */
private fun withUri(line: String, uri: String): String {
    val at = line.indexOf("URI=\"")
    if (at < 0) return line
    val close = line.indexOf('"', at + 5)
    if (close < 0) return line
    return line.substring(0, at + 5) + uri + line.substring(close)
}

/** The file extension of [address] with its dot, which FFmpeg's extension check may look at, or nothing. */
private fun extensionOf(address: String): String {
    val name = address.substringBefore('#').substringBefore('?').substringAfterLast('/')
    val extension = name.substringAfterLast('.', "")
    return if (extension.length in 1..5 && extension.all { it.isLetterOrDigit() }) ".$extension" else ""
}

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
        if (segment.dateMicros != null && other.dateMicros != null &&
            abs(segment.dateMicros - other.dateMicros) > SEGMENT_TOLERANCE_MICROS
        ) {
            return false
        }
    }
    return shared > 0
}

/** How far two variants' segment boundaries may lie apart: under two frames at 30 frames a second. */
private const val SEGMENT_TOLERANCE_MICROS = 50_000L

/**
 * Serves one variant of a master playlist to FFmpeg at addresses of its own, and moves the stream
 * to another variant between two segments. See the note at the top of this file.
 *
 * A playlist may name another `EXT-X-MAP` after a discontinuity, as an inserted advertisement or an
 * encoder restart writes it (#621). FFmpeg's MP4 reader keeps the first `moov` it reads and skips
 * every later one, so each segment after such a map is written for the first map, as a variant
 * change writes it. Such a part usually starts its own times again, and FFmpeg's HLS reader does
 * nothing at a discontinuity. So once a playlist has a second map, each part after the first one
 * served moves its times to where the part before it ends.
 *
 * A live playlist is read again at every reload. A reload that gains what the switch does not
 * serve, such as a map in another codec, is served up to that map, and the stream holds its
 * variant, refusing every [request], until a reload reads whole again. Failing the reload instead
 * made FFmpeg drop the playlist for good.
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
) {
    private val lock = Mutex()
    private val target = atomic(initial)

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

    /** True once a stream with an initialization has moved, from when its segments are written again. */
    private var rewrites = false

    /** True once a playlist had a map other than [init], from when each part's times move (#621). */
    private var layered = false

    /** The discontinuity sequence number of the first segment served, whose part keeps its times. */
    private var anchor: Long? = null

    /** How far each later part's times move, in microseconds, by its discontinuity sequence number. */
    private val shifts = HashMap<Long, Long>()

    /** The segment read whole last, and where its pictures end as served, in microseconds. */
    private var lastEnd: Pair<Long, Long>? = null

    /** The segment served last and its variant, or null when it was served as it is. */
    private var written: Pair<Long, Int>? = null

    /** The keys read so far, by address, under a lock of their own: a move reads one with [lock] released. */
    private val keys = HashMap<String, ByteArray>()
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
    fun owns(address: String): Boolean = address.startsWith(ROOT)

    /** Opens [address], one of this switch's own, or answers null when it names nothing. */
    suspend fun open(address: String): MediaIo? = when {
        address == PLAYLIST -> playlist()
        address.startsWith(INIT) -> lock.withLock { init }?.let { opened(it) }
        address.startsWith(SEGMENT) -> segment(address)
        else -> null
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
    suspend fun nameOf(address: String): String = lock.withLock {
        when {
            address == PLAYLIST -> addresses[target.value]
            address.startsWith(INIT) -> init?.address
            address.startsWith(SEGMENT) -> sequenceOf(address)?.let(::find)?.second?.address
            else -> null
        } ?: address
    }

    /**
     * Moves the stream to the variant at [index], or to the one the player would choose for null.
     * True when the next segment FFmpeg asks for is that variant's. False when the stream must
     * open again for it: the variants do not share their segments, their codecs or their sound
     * differ, the playlist is one this switch does not serve, the segments are MP4 in another
     * codec than H.264, HEVC, AV1 and VP9, or laid out in other tracks, or they are WebM whose
     * headers count time in different scales.
     */
    suspend fun request(index: Int?): Boolean {
        // What the move starts from, read under the lock. The network reads that follow run with
        // it released: the demux thread waits on this lock inside FFmpeg's segment open, and a
        // playlist and two initializations from a slow origin held it for round trips at the
        // moment the bandwidth was short (#860).
        val start = lock.withLock {
            val current = listed ?: return false
            if (passedThrough || frozen) return false
            val wanted = index ?: choose()
            if (wanted !in addresses.indices) return false
            if (wanted == target.value) return true
            if (!sameKind(traits[target.value], traits[wanted])) return false
            Start(current, wanted, target.value, init, base, HashMap(fits), HashMap(helds))
        }
        val next = try {
            load(start.wanted)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            null
        } ?: return false
        if (!sameSegments(start.current.playlist, next.playlist)) return false
        val planned = if (start.current.playlist.init == null) null else try {
            planned(start, next) ?: return false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return false
        }
        return lock.withLock {
            // Another move, or a playlist the switch stopped serving, while the lock was free.
            if (passedThrough || frozen || target.value != start.from) return@withLock false
            val now = listed ?: return@withLock false
            // A live reload of the same variant is routine while the playlist was read; it still
            // has to share its segments with the new one.
            if (now !== start.current && (now.variant != start.current.variant || !sameSegments(now.playlist, next.playlist))) {
                return@withLock false
            }
            if (planned != null) {
                if (base == null) base = planned.base
                for ((key, fit) in planned.fits) if (key !in fits) fits[key] = fit
                for ((key, held) in planned.helds) if (key !in helds) helds[key] = held
                rewrites = true
            }
            loaded[start.wanted] = next
            target.value = start.wanted
            true
        }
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

    /** A reader of the initialization [of], in plain bytes. */
    private suspend fun opened(of: HlsInit): MediaIo? {
        val reader = sliceOf(of.address, of.offset, of.length) ?: return null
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
        val vector = iv ?: ByteArray(16) { if (it < 8) 0 else (sequence ushr (8 * (15 - it))).toByte() }
        return try {
            Aes128Cbc.decrypt(bytes, key, vector)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("$name cannot be decrypted: ${failure.message}", failure)
        }
    }

    /** The sixteen bytes of the key at [address], read once. */
    private suspend fun keyAt(address: String): ByteArray? {
        keyLock.withLock { keys[address] }?.let { return it }
        val reader = openAddress(address) ?: return null
        val key = try {
            readWhole(reader, MAX_KEY_BYTES, address)
        } finally {
            reader.close()
        }
        check(key.size == 16) { "the key at $address has ${key.size} bytes, and an AES-128 key has 16" }
        keyLock.withLock { keys[address] = key }
        return key
    }

    private suspend fun playlist(): MediaIo? = lock.withLock {
        val variant = target.value
        val address = addresses[variant]
        val reader = openAddress(address) ?: return null
        if (passedThrough) return reader
        val location: String
        val bytes = try {
            location = reader.location ?: address
            readPlaylist(reader, address)
        } finally {
            reader.close()
        }
        // A reload FFmpeg reads from this switch once it holds its addresses: one that gained a map
        // it cannot serve is served up to it, so the stream plays on rather than fail its reload (#621).
        val playlist = readSwitchablePlaylist(bytes.decodeToString(), location, keepUpToAMap = listed != null)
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
                return BytesMediaIo(last.playlist.served.encodeToByteArray(), PLAYLIST)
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
        BytesMediaIo(playlist.served.encodeToByteArray(), PLAYLIST)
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
            // A stream that has ended ends there, and what it leaves out is told once (#1016).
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
            readSwitchablePlaylist(readPlaylist(reader, address).decodeToString(), reader.location ?: address)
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
        val encrypted: Boolean,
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
            val variant = target.value
            val found = loaded[variant]?.let { read -> read.playlist.at(sequence)?.let { read to it } }
                // A live variant that had not listed the segment yet when the stream moved to it.
                ?: reloaded(variant)?.let { read -> read.playlist.at(sequence)?.let { read to it } }
                ?: find(sequence)
                ?: return null
            val segment = found.second
            val map = segment.init ?: found.first.playlist.init
            val first = init
            val anchored = anchor ?: segment.discontinuitySequence.also { anchor = it }
            // Each part but the first served moves its times once the stream has had a second map (#621).
            val moves = layered && first != null && segment.discontinuitySequence != anchored
            Asked(
                owner = found.first,
                segment = segment,
                map = map,
                written = rewrites || moves || (map != null && first != null && !map.sameBytes(first)),
                fit = map?.let { fits[FitKey(variant, keyOf(it))] },
                moves = moves,
                // FFmpeg decrypts a segment of a playlist with no initialization, whose key it was shown.
                encrypted = first != null && segment.key.isNotEmpty(),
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
        if (fit !is Fit.Plans && renumbered == null && !asked.encrypted && !asked.whole) return reader
        val bytes = try {
            readWhole(reader, MAX_SEGMENT_BYTES, segment.address)
        } finally {
            reader.close()
        }
        val plain = if (asked.encrypted) {
            decrypted(bytes, segment.keyAddress, segment.keyIv, segment.sequence, segment.address) ?: return null
        } else {
            bytes
        }
        val timeline = asked.timeline
        val own = if (timeline != null && asked.whole) trackOf(segment, timeline.first, read) else null
        val shift = if (fit is Fit.Plans && asked.moves && timeline != null) shiftOf(asked.owner.playlist.segments, segment, plain, timeline, read) else 0L
        val end = own?.let { endMicros(plain, it) }
        val joined = lock.withLock {
            if (asked.moves && segment.discontinuitySequence !in shifts) shifts[segment.discontinuitySequence] = shift
            for ((key, held) in read) if (key !in helds) helds[key] = held
            val map = asked.map
            if (fit != null && map != null && FitKey(variant, keyOf(map)) !in fits) fits[FitKey(variant, keyOf(map))] = fit
            if (end != null) lastEnd = sequence to end + shift
            // Anything but the segment after the last one written, of the same variant, is a join,
            // and so is the first segment of a part.
            (written != (sequence - 1 to variant) || segment.discontinuity).also {
                written = if (fit is Fit.Plans) sequence to variant else null
            }
        }
        val served = when {
            fit is Fit.Plans -> Fmp4Rewrite.rewrite(plain, fit.plans.map { Fmp4Rewrite.Plan(it.source, it.target, shift, it.endMicros, joined) })
            renumbered != null -> Webm.retrack(plain, renumbered)
            else -> plain
        }
        return BytesMediaIo(served, segment.address)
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
        val first = segments[at]
        val before = segments[at - 1]
        val firstBytes = if (first.sequence == segment.sequence) plain else plainOf(first) ?: return 0L
        val start = startMicros(firstBytes, trackOf(first, timeline.first, helds) ?: return 0L) ?: return 0L
        val end = timeline.lastEnd?.takeIf { it.first == before.sequence }?.second ?: run {
            val bytes = plainOf(before) ?: return 0L
            val moved = shiftOf(segments, before, bytes, timeline, helds, depth + 1)
            (endMicros(bytes, trackOf(before, timeline.first, helds) ?: return 0L) ?: return 0L) + moved
        }
        return end - start
    }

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

    private fun sequenceOf(address: String): Long? = address.substring(SEGMENT.length).substringBefore('.').toLongOrNull()

    /** The segment [sequence] of the variant that plays, else of the playlist FFmpeg read it in, with the playlist that lists it. */
    private fun find(sequence: Long): Pair<Loaded, HlsSegment>? =
        (sequenceOf(loaded[target.value]) + sequenceOf(listed) + loaded.asSequence())
            .firstNotNullOfOrNull { read -> read?.playlist?.at(sequence)?.let { read to it } }

    companion object {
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
                from.videoCodec == to.videoCodec && (from.attributes["AUDIO"] == null) == (to.attributes["AUDIO"] == null)

        /**
         * How segments with the tracks [own] are written for a reader that holds [base]: each
         * picture and sound track for the one of its kind at the same place. Null when the two
         * hold other kinds of track, or a different number of one kind, or a pair that a decoder
         * cannot take in band.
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
                    if (!Fmp4Rewrite.joins(from[i], to[i])) return null
                    // A decoder takes another picture size from parameter sets written in band, which
                    // H.264 and HEVC have, or from a key frame that states it, as in AV1 and VP9.
                    if (kind == "vide" && Fmp4Rewrite.inBandParameterSets(from[i], to[i]) == null &&
                        !Fmp4Rewrite.describedByKeyFrames(from[i], to[i])
                    ) return null
                    out += Fmp4Rewrite.Plan(from[i], to[i], shiftMicros = 0, endMicros = null)
                }
            }
            // The order of the first initialization's tracks, which is the order its fragments had.
            return out.sortedBy { plan -> base.indexOf(plan.target) }
        }

        /** The most an initialization may hold. One is a few kilobytes. */
        private const val MAX_INIT_BYTES: Long = 4L shl 20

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
private suspend fun readWhole(reader: MediaIo, limit: Long, name: String): ByteArray {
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
