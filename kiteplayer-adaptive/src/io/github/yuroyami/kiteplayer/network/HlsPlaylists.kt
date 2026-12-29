@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.VariantFit
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.VideoSize
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/*
 * The reader of HLS playlists, master and media, with no FFmpeg and no network (#1006). The FFmpeg
 * backend and the network module both read playlists through it. RFC 8216 is the HLS
 * specification, and RFC 3986 defines how a relative address resolves.
 *
 * Every declaration here is internal API between KitePlayer's own modules.
 */

/**
 * The attributes of an HLS tag, as RFC 8216, section 4.2, defines an attribute list: `NAME=value`
 * pairs separated by commas, where a quoted value may hold commas. Quotes are removed.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun parseHlsAttributes(list: String): Map<String, String> {
    val attributes = LinkedHashMap<String, String>()
    var at = 0
    while (at < list.length) {
        val equals = list.indexOf('=', at)
        if (equals < 0) break
        val name = list.substring(at, equals).trim()
        val valueStart = equals + 1
        val value: String
        val next: Int
        if (valueStart < list.length && list[valueStart] == '"') {
            val close = list.indexOf('"', valueStart + 1).let { if (it < 0) list.length else it }
            value = list.substring(valueStart + 1, close)
            next = list.indexOf(',', close).let { if (it < 0) list.length else it + 1 }
        } else {
            val comma = list.indexOf(',', valueStart).let { if (it < 0) list.length else it }
            value = list.substring(valueStart, comma).trim()
            next = comma + 1
        }
        if (name.isNotEmpty()) attributes[name] = value
        at = next
    }
    return attributes
}

/**
 * One variant of a master playlist: its `EXT-X-STREAM-INF` attributes and the lines it uses.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsVariant(public val tagLine: Int, public val uriLine: Int, public val attributes: Map<String, String>) {
    /** The peak bitrate in bits per second, which RFC 8216 requires every variant to state. */
    public val bandwidth: Long = attributes["BANDWIDTH"]?.toLongOrNull() ?: 0L

    /** The picture height in pixels, or null when the variant does not state its size. */
    public val height: Int? = attributes["RESOLUTION"]?.substringAfter('x', "")?.trim()?.toIntOrNull()

    /** The picture width in pixels, or null when the variant does not state its size. */
    public val width: Int? = attributes["RESOLUTION"]?.substringBefore('x', "")?.trim()?.toIntOrNull()

    /** The picture size, or null when the variant does not state both sides. */
    public val size: VideoSize? = if (width != null && height != null && width > 0 && height > 0) VideoSize(width, height) else null

    /** The highest frame rate, or null when the variant does not state it. */
    public val frameRate: Double? = attributes["FRAME-RATE"]?.toDoubleOrNull()?.takeIf { it > 0.0 && it.isFinite() }

    /** The RFC 6381 names of the variant's codecs, in lower case, or empty when it names none. */
    public val codecs: List<String> = attributes["CODECS"]?.split(',')?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }.orEmpty()

    /** True when the variant names its codecs and none of them is a video codec. */
    public val audioOnly: Boolean = height == null && codecs.isNotEmpty() && codecs.none { hlsVideoCodecFamily(it) != null }

    /**
     * The family of the variant's video codec, `avc`, `hevc` or the RFC 6381 name of another, or
     * null when the variant names no video codec. A decoder follows a change inside one family.
     */
    public val videoCodec: String? = codecs.firstNotNullOfOrNull(::hlsVideoCodecFamily)

    /** True for a PQ or HLG picture. */
    public val hdr: Boolean = attributes["VIDEO-RANGE"].let { it == "PQ" || it == "HLG" }

    /**
     * True for Dolby Vision profile 5, whose picture has no HDR10 or SDR base layer. The engine
     * composes each of its frames into HDR10 on the processor, which costs tens of milliseconds a
     * frame at 1080p and more than a phone has at 4K, so it plays only when nothing else is offered.
     */
    public val dolbyVisionOnly: Boolean = codecs.any { it.startsWith("dvh1.05") || it.startsWith("dvhe.05") }

    /** The codecs on top of [codecs], as written, such as `dvh1.08.07/db4h`, or null (#1709). */
    public val supplementalCodecs: String? = attributes["SUPPLEMENTAL-CODECS"]?.takeIf { it.isNotBlank() }

    /** How much the service wants this variant to play, or null (#1709). */
    public val score: Double? = attributes["SCORE"]?.toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }

    /** The layout a 3D or a 360 degree picture needs, or null (#1709). */
    public val videoLayout: String? = attributes["REQ-VIDEO-LAYOUT"]?.takeIf { it.isNotBlank() }

    /** False when [videoLayout] has a word that no renderer here knows, and the HLS specification forbids such a variant. */
    public val hasKnownLayout: Boolean = videoLayout == null || videoLayout.split(',', '/').all { it.trim() in KNOWN_LAYOUTS }

    /** The camera this variant shows, by its place in [hlsCameraAngles], or null when the stream has one (#1592). */
    public val angle: Int? = attributes[ANGLE]?.toIntOrNull()

    /** The network this variant is on, which content steering chooses by (#1426). */
    internal val pathway: String get() = attributes["PATHWAY-ID"] ?: "."
}

/** This variant as the player tells it to an app, at the place [index] of its playlist. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun HlsVariant.asStreamVariant(index: Int): StreamVariant = StreamVariant(
    index = index,
    bitrate = bandwidth,
    width = width,
    height = height,
    frameRate = frameRate,
    codecs = attributes["CODECS"],
    hdr = hdr,
    supplementalCodecs = supplementalCodecs,
    score = score,
    videoLayout = videoLayout,
    angle = angle,
)


/** The layouts of `REQ-VIDEO-LAYOUT` that play: one eye or two, flat, all around and the half in front. */
private val KNOWN_LAYOUTS = setOf("CH-MONO", "CH-STEREO", "PROJ-RECT", "PROJ-EQUI", "PROJ-HEQU")

/** The layouts that show as a plain flat picture. */
private val FLAT_LAYOUTS = setOf("CH-MONO", "PROJ-RECT")

/**
 * The family of the video codec that [name], an entry of a variant's `CODECS`, names: `avc`, `hevc`
 * or the RFC 6381 name of another. Null for a sound, a subtitle or a name this does not know. WebM
 * streams also write the short names `vp9` and `vp8` (#1331). The one table of these names, which
 * the choice of a variant and the choice of its decoder both read.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsVideoCodecFamily(name: String): String? = when (name.trim().lowercase().substringBefore('.')) {
    "avc1", "avc3", "dva1", "dvav" -> "avc"
    "hvc1", "hev1", "dvh1", "dvhe" -> "hevc"
    "vvc1", "vvi1" -> "vvc1"
    "av01", "dav1" -> "av01"
    "vp09", "vp9" -> "vp09"
    "vp08", "vp8" -> "vp08"
    "mp4v" -> "mp4v"
    else -> null
}

/**
 * Chooses the variant to play. A variant whose every codec [decodable] accepts wins over one with
 * a codec this build cannot decode (#625), so a master that offers each quality with AAC and with
 * E-AC-3 plays the AAC one where no E-AC-3 decoder exists. Then a variant with a picture wins over
 * one with sound only, one without Dolby Vision profile 5 over one with it, because profile 5 is
 * composed on the processor, and HDR over SDR when [fit] says the output shows HDR, SDR over HDR
 * otherwise (#447). Among the rest, the variant with the highest bitrate within [maxBitrate],
 * [maxVideoHeight] and [fit]'s pixel cap plays, and the first one listed wins a tie.
 * When none fits, the one with the lowest bitrate plays.
 *
 * A variant with a layout this does not know never plays beside one it knows, and a flat one wins over a 3D or a 360 degree one.
 * Where every variant has a `SCORE`, the highest one decides in place of the bitrate. Where none has, an output that shows
 * HDR gets the version of the picture chosen that has Dolby Vision or HDR10+ on top (#1709).
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun chooseHlsVariant(
    variants: List<HlsVariant>,
    maxBitrate: Long?,
    maxVideoHeight: Int?,
    fit: VariantFit? = null,
    decodable: (String) -> Boolean = { true },
): HlsVariant {
    require(variants.isNotEmpty()) { "a master playlist has at least one variant" }
    var pool = variants
    fun prefer(keep: (HlsVariant) -> Boolean) {
        pool.filter(keep).takeIf { it.isNotEmpty() }?.let { pool = it }
    }
    prefer { it.hasKnownLayout }
    prefer { variant -> variant.codecs.all(decodable) }
    prefer { !it.audioOnly }
    prefer { it.videoLayout == null || it.videoLayout.split(',', '/').all { word -> word.trim() in FLAT_LAYOUTS } }
    prefer { !it.dolbyVisionOnly }
    val showsHdr = fit?.showsHdr == true
    prefer { it.hdr == showsHdr }
    val pixelCap = fit?.pixelCap(pool.mapNotNull { it.size })
    val fitting = pool.filter { variant ->
        (maxBitrate == null || variant.bandwidth <= maxBitrate) &&
            (maxVideoHeight == null || variant.height == null || variant.height <= maxVideoHeight) &&
            (pixelCap == null || variant.size == null || variant.size.width.toLong() * variant.size.height <= pixelCap)
    }
    if (fitting.isEmpty()) return pool.minBy { it.bandwidth }
    if (variants.all { it.score != null }) {
        return fitting.maxWith(compareBy<HlsVariant> { it.score }.thenBy { it.bandwidth }.thenBy { it.height ?: 0 })
    }
    val best = fitting.maxWith(compareBy<HlsVariant> { it.bandwidth }.thenBy { it.height ?: 0 })
    if (!showsHdr || best.supplementalCodecs != null) return best
    return fitting.filter { it.supplementalCodecs != null && it.hdr && it.size == best.size && it.frameRate == best.frameRate }
        .maxByOrNull { it.bandwidth } ?: best
}

/**
 * A master playlist with one variant kept: the playlist FFmpeg reads, every variant it offered in
 * playlist order, the place of the kept one in that list, and the [backups] of what it kept.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsMaster(
    public val playlist: String,
    public val variants: List<HlsVariant>,
    public val chosen: Int,
    public val backups: List<HlsBackup> = emptyList(),
    /** The address of each variant's playlist, as the master writes it, in the order of [variants]. */
    public val addresses: List<String> = emptyList(),
) {
    /** [playlist] with the kept variant's playlist at [address] (#464). */
    public fun servedFrom(address: String): String {
        val lines = playlist.split('\n').toMutableList()
        val tag = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF:") }
        val uri = (tag + 1 until lines.size).firstOrNull { lines[it].isNotBlank() && !lines[it].startsWith("#") } ?: return playlist
        lines[uri] = address
        return lines.joinToString("\n")
    }
}

/**
 * A playlist the kept master names, by its address as written, and the playlists of its backup
 * variants that stand in for it, in the master's order (#440).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsBackup(
    public val primary: String,
    public val alternatives: List<String>,
    /** The content steering pathway of [primary] and then of each of [alternatives] (#1426). */
    public val pathways: List<String> = emptyList(),
    /** The `STABLE-VARIANT-ID` or `STABLE-RENDITION-ID`, the same on each pathway, or null (#1583). */
    public val stableId: String? = null,
    /** Whether it is the playlist of a rendition and not of a variant. */
    public val isRendition: Boolean = false,
)

/**
 * The backups of [chosen] among [variants] (#440): the variants that RFC 8216 calls redundant,
 * every attribute the same but the address. The rendition groups they name may
 * differ, as a backup on another network names its own, and each rendition of [chosen]'s groups
 * then has for backup the rendition of the same type, language and name in theirs. Content
 * steering's `PATHWAY-ID` names the network, so it differs between backups too. With [alone], a
 * playlist that has no backup is listed as well.
 */
internal fun backupsOf(chosen: HlsVariant, variants: List<HlsVariant>, lines: List<String>, alone: Boolean = false): List<HlsBackup> {
    val groupTypes = listOf("AUDIO", "VIDEO", "SUBTITLES")
    val ignored = groupTypes.toSet() + "CLOSED-CAPTIONS" + "PATHWAY-ID"
    fun identity(variant: HlsVariant) = variant.attributes.filterKeys { it !in ignored }
    fun pathways(alternatives: List<HlsVariant>) = listOf(chosen.pathway) + alternatives.map { it.pathway }
    val backups = variants.filter { it !== chosen && identity(it) == identity(chosen) && lines[it.uriLine].trim() != lines[chosen.uriLine].trim() }
    if (backups.isEmpty() && !alone) return emptyList()
    val address = lines[chosen.uriLine].trim()
    val out = mutableListOf(HlsBackup(address, backups.map { lines[it.uriLine].trim() }, pathways(backups), chosen.attributes["STABLE-VARIANT-ID"]))
    val renditions = lines.filter { it.startsWith("#EXT-X-MEDIA:") }.map { parseHlsAttributes(it.substringAfter(':')) }
    for (type in groupTypes) {
        val group = chosen.attributes[type] ?: continue
        for (rendition in renditions.filter { it["TYPE"] == type && it["GROUP-ID"] == group }) {
            val uri = rendition["URI"] ?: continue
            val alternatives = backups.mapNotNull { backup ->
                val theirs = backup.attributes[type]?.takeIf { it != group } ?: return@mapNotNull null
                renditions.firstOrNull {
                    it["TYPE"] == type && it["GROUP-ID"] == theirs && it["LANGUAGE"] == rendition["LANGUAGE"] && it["NAME"] == rendition["NAME"]
                }?.get("URI")?.let { it to backup }
            }.distinctBy { it.first }
            if (alternatives.isEmpty() && !alone) continue
            val places = pathways(alternatives.map { it.second })
            out += HlsBackup(uri, alternatives.map { it.first }, places, rendition["STABLE-RENDITION-ID"], isRendition = true)
        }
    }
    return out
}

/** The lines of the playlist [text], without a byte order mark. */
internal fun hlsLines(text: String): List<String> = text.removePrefix("\uFEFF").split('\n').map { it.removeSuffix("\r") }

/** The variants of the master playlist of [lines], in its order. Empty for a media playlist. */
internal fun hlsVariants(lines: List<String>): List<HlsVariant> {
    val variants = mutableListOf<HlsVariant>()
    var index = 0
    while (index < lines.size) {
        val line = lines[index]
        if (line.startsWith("#EXT-X-STREAM-INF:")) {
            // The address is the next line that is not blank and not a comment.
            var uri = index + 1
            while (uri < lines.size && (lines[uri].isBlank() || (lines[uri].startsWith("#") && !lines[uri].startsWith("#EXT")))) uri++
            if (uri < lines.size && !lines[uri].startsWith("#")) {
                variants += HlsVariant(index, uri, parseHlsAttributes(line.substringAfter(':')))
                index = uri + 1
                continue
            }
        }
        index++
    }
    return variants
}

/** The places in [variants] of those whose layout is known, or of all of them when none is (#1709). */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun playableHlsVariants(variants: List<HlsVariant>): Set<Int> =
    variants.indices.filterTo(LinkedHashSet()) { variants[it].hasKnownLayout }.ifEmpty { variants.indices.toSet() }

/**
 * [text] with only the chosen variant left, or null when [text] is not a master playlist. The
 * variant at [wanted] in playlist order is kept when there is one; otherwise [chooseHlsVariant]
 * chooses by [maxBitrate] and [maxVideoHeight].
 *
 * FFmpeg's HLS demuxer opens every variant of a master playlist and keeps reading each one while
 * any of its streams is in use, so a master playlist handed over whole downloads several copies of
 * the media. This keeps the header tags, the chosen `EXT-X-STREAM-INF` tag and its address, and
 * the `EXT-X-MEDIA` renditions of the groups that the chosen variant names. It drops the other
 * variants, every `EXT-X-I-FRAME-STREAM-INF` tag, and the renditions of other groups. Relative
 * addresses stay as they are, so the playlist must be read against its own address. The chosen
 * variant's backups are kept apart, in [HlsMaster.backups], for the opener to fail over to (#440).
 * A variant whose index is in [refused] is never kept, because no key opens it (#1514), and one of another camera than
 * the first variant's only when [wanted] names it (#1592).
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun keepOneHlsVariant(
    text: String,
    maxBitrate: Long?,
    maxVideoHeight: Int?,
    wanted: Int? = null,
    fit: VariantFit? = null,
    decodable: (String) -> Boolean = { true },
    refused: Set<Int> = emptySet(),
): HlsMaster? {
    val lines = hlsLines(text)
    val variants = hlsVariants(lines)
    if (variants.isEmpty()) return null
    val plays = playableHlsVariants(variants)
    val offered = variants.filterIndexed { at, _ -> at !in refused && at in plays }.ifEmpty { variants }
    val film = offered.filter { it.angle == variants.first().angle }.ifEmpty { offered }
    val chosen = wanted?.let(variants::getOrNull)?.takeIf { it in offered } ?: chooseHlsVariant(film, maxBitrate, maxVideoHeight, fit, decodable)
    // The rendition group of each type that the chosen variant names, if any.
    val groups = listOf("AUDIO", "VIDEO", "SUBTITLES", "CLOSED-CAPTIONS").associateWith { chosen.attributes[it] }
    val dropped = HashSet<Int>()
    for (variant in variants) {
        if (variant !== chosen) {
            dropped += variant.tagLine
            dropped += variant.uriLine
        }
    }
    lines.forEachIndexed { at, line ->
        when {
            line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") -> dropped += at
            line.startsWith("#EXT-X-MEDIA:") -> {
                val rendition = parseHlsAttributes(line.substringAfter(':'))
                val wanted = groups[rendition["TYPE"]]
                if (wanted == null || wanted != rendition["GROUP-ID"]) dropped += at
            }
        }
    }
    return HlsMaster(
        lines.filterIndexed { at, _ -> at !in dropped }.joinToString("\n"),
        variants,
        variants.indexOf(chosen),
        backupsOf(chosen, variants, lines),
        variants.map { lines[it.uriLine].trim() },
    )
}

/**
 * One segment of a media playlist: where its bytes are, when it plays, and what must match to stand in for another.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsSegment(
    public val sequence: Long,
    public val address: String,
    /** Where the segment starts in [address], which is not zero for a byte range. */
    public val offset: Long,
    /** How many bytes the segment has, or null for all of [address]. */
    public val length: Long?,
    public val durationMicros: Long,
    /** The time from the playlist's first segment to this one. */
    public val startMicros: Long,
    public val dateMicros: Long?,
    public val discontinuity: Boolean,
    /** The `EXT-X-KEY` attributes that decrypt the segment, its address resolved, or empty for none. */
    public val key: String,
    /** Where the key of [key] is, and its IV when the tag states one. */
    public val keyAddress: String? = null,
    public val keyIv: ByteArray? = null,
    /** The `EXT-X-MAP` before the segment, or null for a playlist with none (#621). */
    public val init: HlsInit? = null,
    /** The discontinuity sequence number of RFC 8216, section 6.2.1, which numbers the parts between discontinuities. */
    public val discontinuitySequence: Long = 0,
    /** Whether `EXT-X-GAP` says that the server does not have the segment, so nothing asks for it (#1708). */
    public val gap: Boolean = false,
)

/**
 * The initialization a playlist's `EXT-X-MAP` names. [key], [keyAddress] and [keyIv] are those of
 * the `EXT-X-KEY` before the tag, as in [HlsSegment], and [sequence] is the number of the segment
 * after it, which is the IV of a key that states none.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsInit(
    public val address: String,
    public val offset: Long,
    public val length: Long?,
    public val key: String = "",
    public val keyAddress: String? = null,
    public val keyIv: ByteArray? = null,
    public val sequence: Long = 0,
) {
    /** True when [other] names the same bytes. */
    public fun sameBytes(other: HlsInit): Boolean = address == other.address && offset == other.offset && length == other.length
}

/**
 * A media playlist the variant switch understands, and the text FFmpeg reads in its place.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsMediaPlaylist internal constructor(
    public val segments: List<HlsSegment>,
    /** The first `EXT-X-MAP`, the one FFmpeg is shown. Each segment names its own in [HlsSegment.init]. */
    public val init: HlsInit?,
    public val ended: Boolean,
    /** The playlist with every segment at an address of the switch. */
    public val served: String,
    /**
     * True when the playlist went on past what the switch understands, an `EXT-X-MAP` after a
     * segment with none, or one the switch cannot write segments for, and this holds only the
     * segments before it (#621).
     */
    public val truncated: Boolean = false,
    /** The served text up to each later `EXT-X-MAP`, by the index of the segment after it. */
    private val cuts: Map<Int, String> = emptyMap(),
) {
    /** The segment numbered [sequence], or null when the playlist does not list it. */
    public fun at(sequence: Long): HlsSegment? {
        val first = segments.firstOrNull()?.sequence ?: return null
        return segments.getOrNull((sequence - first).toInt())?.takeIf { it.sequence == sequence }
    }

    /**
     * This playlist up to the segment at [index], which a later `EXT-X-MAP` starts (#621). A live
     * playlist is served as one that goes on past it. A playlist that has ended keeps its end, so
     * the stream ends at the cut and can still seek (#1016). Null when no map starts that segment.
     */
    public fun upTo(index: Int): HlsMediaPlaylist? =
        cuts[index]?.let { cut ->
            val served = if (ended) cut.trimEnd('\n') + "\n#EXT-X-ENDLIST\n" else cut
            HlsMediaPlaylist(segments.subList(0, index).toList(), init, ended = ended, served = served, truncated = true)
        }
}

/**
 * Reads the media playlist [text], whose addresses resolve against [base], or answers null when
 * it is no media playlist or uses something the variant switch does not serve: variables
 * (`EXT-X-DEFINE` or a `{$name}`), a segment before the first `EXT-X-MAP`, or a key method other
 * than AES-128. Such a playlist reaches FFmpeg as the server sent it, and a variant change opens
 * the stream again. With [keepUpToAMap], a playlist that only goes on past an `EXT-X-MAP` after
 * segments with none is read up to it instead, and marked [HlsMediaPlaylist.truncated].
 *
 * The served text names the first map at [servedInit] and each segment at [servedSegment]
 * followed by its sequence number, each with the extension of the address it stands for.
 *
 * Each `EXT-X-MAP` applies to the segments after it, up to the next one (RFC 8216, section
 * 4.3.2.5), as an inserted advertisement writes one after a discontinuity (#621). The served text
 * names only the first, because FFmpeg's MP4 reader keeps the first `moov` it reads.
 *
 * The served text keeps every `EXT-X-KEY` line, with its address resolved, so FFmpeg decrypts each
 * segment itself. The switch gives each address the bytes encrypted as the served text says (#866).
 * An `EXT-X-DATERANGE` line names the assets of an interstitial by their resolved addresses too.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun readSwitchablePlaylist(
    text: String,
    base: String,
    servedInit: String,
    servedSegment: String,
    keepUpToAMap: Boolean = false,
): HlsMediaPlaylist? {
    // A variable may come from the master or the address, which only FFmpeg puts in.
    if ("{$" in text) return null
    var started = false
    var sequence = 0L
    var duration = 0L
    var date: Long? = null
    var carried: Long? = null
    var gap = false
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
            line.startsWith("#EXT-X-BYTERANGE:") -> range = parseHlsByteRange(line.substringAfter(':')) ?: return null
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
                served.append(if (uri == null) line else withUri(line, uri)).append('\n')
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
                val bytes = attributes["BYTERANGE"]?.let { parseHlsByteRange(it) ?: return null }
                map = HlsInit(address, bytes?.second ?: 0L, bytes?.first, key, keyAddress, keyIv, sequence)
                if (init == null) {
                    init = map
                    served.append("#EXT-X-MAP:URI=\"").append(servedInit).append(extensionOf(address)).append("\"\n")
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
            line == "#EXT-X-GAP" -> {
                gap = true
                served.append(line).append('\n')
            }
            line == "#EXT-X-ENDLIST" -> {
                ended = true
                served.append(line).append('\n')
            }
            line.startsWith("#EXT-X-DATERANGE:") -> served.append(withAssetsResolved(line, base)).append('\n')
            line.startsWith("#") -> served.append(line).append('\n')
            else -> {
                val address = Playlists.resolve(base, line)
                val bytes = range
                val offset = if (bytes == null) 0L else bytes.second ?: rangeEnds[address] ?: 0L
                if (bytes != null) rangeEnds[address] = offset + bytes.first
                val ownDate = date ?: carried.takeIf { !discontinuity }
                segments += HlsSegment(sequence, address, offset, bytes?.first, duration, start, ownDate, discontinuity, key, keyAddress, keyIv, map, part, gap)
                served.append(servedSegment).append(sequence).append(extensionOf(address)).append('\n')
                carried = ownDate?.plus(duration)
                start += duration
                sequence++
                duration = 0L
                date = null
                discontinuity = false
                gap = false
                range = null
            }
        }
    }
    if (!started) return null
    return HlsMediaPlaylist(segments, init, if (truncated) false else ended, served.toString(), truncated, cuts)
}

/** The sixteen bytes of an `IV` attribute, `0x` and up to 32 hexadecimal digits of one number, or null for anything else. */
private fun parseIv(value: String): ByteArray? {
    if (!value.startsWith("0x", ignoreCase = true) || value.length !in 3..34) return null
    val digits = value.substring(2).padStart(32, '0')
    if (digits.any { it !in '0'..'9' && it.lowercaseChar() !in 'a'..'f' }) return null
    return ByteArray(16) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

/**
 * `n[@o]`, as `EXT-X-BYTERANGE` and the `BYTERANGE` of another tag write it: the length, and the
 * offset when it is stated. Null for a text that is not one, a range whose offset does not read
 * included, because reading on from another place would play the wrong bytes.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun parseHlsByteRange(value: String): Pair<Long, Long?>? {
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

private val ASSET_ADDRESS = Regex("([:,]\\s*X-ASSET-(?:URI|LIST)=\")([^\"]*)\"")

/**
 * [line], an `EXT-X-DATERANGE` tag, with the addresses of an interstitial's assets resolved against
 * [base]. The served playlist has an address of the switch, where a relative one finds nothing.
 */
private fun withAssetsResolved(line: String, base: String): String =
    ASSET_ADDRESS.replace(line) { found -> found.groupValues[1] + Playlists.resolve(base, found.groupValues[2]) + "\"" }

/** The file extension of [address] with its dot, which FFmpeg's extension check may look at, or nothing. */
private fun extensionOf(address: String): String {
    val name = address.substringBefore('#').substringBefore('?').substringAfterLast('/')
    val extension = name.substringAfterLast('.', "")
    return if (extension.length in 1..5 && extension.all { it.isLetterOrDigit() }) ".$extension" else ""
}

/**
 * One segment of a media playlist: its sequence number, address, length and date, if it has one,
 * and the events the DASH stand-in placed in it (#702), each at its offset into the segment as its
 * position.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class DatedSegment(
    public val sequence: Long,
    public val address: String,
    public val durationMicros: Long,
    public val dateMicros: Long?,
    public val events: List<io.github.yuroyami.kiteplayer.TimedEvent> = emptyList(),
    /** The segment's start on the DASH stand-in's plan, which places the events found in segments (#702), or null. */
    public val planMicros: Long? = null,
    /** Where the segment starts in the file at [address], as its `EXT-X-BYTERANGE` says, and 0 for a whole file. */
    public val byteOffset: Long = 0L,
)

/**
 * A media playlist's segments, whether it has ended, as `EXT-X-ENDLIST` says, and its
 * date ranges (#702), each at position zero until the stream's timeline places it. A range is every
 * `EXT-X-DATERANGE` tag of one `ID`, put together (#1201).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class DatedPlaylist(
    public val segments: List<DatedSegment>,
    public val ended: Boolean,
    public val dateRanges: List<io.github.yuroyami.kiteplayer.HlsDateRange> = emptyList(),
    /**
     * The attributes of each `ID` that `EXT-X-DATERANGE` tags name, one with no `START-DATE` among
     * them, because the tag that starts a range may have left a live playlist already (#1201).
     */
    public val dateRangeAttributes: List<Map<String, String>> = emptyList(),
)

/**
 * The segments of the media playlist [text], their addresses resolved against [base] as FFmpeg
 * resolves them, or null when [text] is a master playlist or no playlist at all. A segment without
 * a date of its own takes the date of the segment before it plus that segment's length, as RFC
 * 8216's clients do, except after `EXT-X-DISCONTINUITY`, where the media may have jumped.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun readDatedPlaylist(text: String, base: String): DatedPlaylist? {
    var started = false
    var sequence = 0L
    var duration: Long? = null
    var ownDate: Long? = null
    var carried: Long? = null
    var discontinuity = false
    var ended = false
    val segments = ArrayList<DatedSegment>()
    val dateRanges = LinkedHashMap<String, Map<String, String>>()
    var events: MutableList<io.github.yuroyami.kiteplayer.TimedEvent>? = null
    var planMicros: Long? = null
    var range: String? = null
    var rangeEnd = 0L
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        if (!started) {
            if (!line.removePrefix("﻿").startsWith("#EXTM3U")) return null
            started = true
            continue
        }
        when {
            line.startsWith("#EXT-X-STREAM-INF") -> return null
            line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
            line.startsWith("#EXTINF:") -> duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1_000_000).toLong() }
            line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> ownDate = parseProgramDateTimeMicros(line.substringAfter(':'))
            line == "#EXT-X-DISCONTINUITY" -> discontinuity = true
            line == "#EXT-X-ENDLIST" -> ended = true
            line.startsWith("#EXT-X-BYTERANGE:") -> range = line.substringAfter(':').trim()
            line.startsWith("#EXT-X-DATERANGE:") -> {
                val attributes = dateRangeAttributes(line.substringAfter(':'), base)
                attributes["ID"]?.let { id -> dateRanges[id] = dateRanges[id].orEmpty() + attributes }
            }
            line.startsWith(STAND_IN_PLAN_TIME_TAG) -> planMicros = line.substringAfter(':').trim().toLongOrNull()
            line.startsWith(STAND_IN_EVENT_TAG) -> readStandInEvent(line)?.let { (offset, event) ->
                val list = events ?: ArrayList<io.github.yuroyami.kiteplayer.TimedEvent>().also { events = it }
                list += event.atOffset(offset)
            }
            line.startsWith("#") -> Unit
            else -> {
                val length = duration ?: 0L
                val date = ownDate ?: carried.takeIf { !discontinuity }
                // A range with no offset goes on where the one before it ended.
                val byteOffset = range?.let { it.substringAfter('@', "").toLongOrNull() ?: rangeEnd } ?: 0L
                rangeEnd = byteOffset + (range?.substringBefore('@')?.toLongOrNull() ?: 0L)
                range = null
                segments += DatedSegment(sequence, Playlists.resolve(base, line), length, date, events.orEmpty(), planMicros, byteOffset)
                events = null
                planMicros = null
                carried = date?.plus(length)
                sequence++
                duration = null
                ownDate = null
                discontinuity = false
            }
        }
    }
    if (!started) return null
    return DatedPlaylist(segments, ended, dateRanges.values.mapNotNull(::hlsDateRange), dateRanges.values.toList())
}

/**
 * An `EXT-X-PROGRAM-DATE-TIME` value, ISO 8601 as RFC 8216 asks, such as
 * `2026-10-07T21:34:00.000Z` or `2026-10-07T23:34:00+02:00`, in microseconds since 1970 UTC, or
 * null for a value that is not one. A zone written without its colon, `+0200`, is read too,
 * because packagers write it, and a time with no zone is read as UTC.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun parseProgramDateTimeMicros(raw: String): Long? {
    val match = PROGRAM_DATE_TIME.matchEntire(raw.trim()) ?: return null
    val g = match.groupValues
    val month = g[2].toInt()
    val day = g[3].toInt()
    val hour = g[4].toInt()
    val minute = g[5].toInt()
    val second = g[6].toInt()
    if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 60) return null
    val seconds = daysFromCivil(g[1].toLong(), month, day) * 86_400 + hour * 3_600L + minute * 60L + second
    val fraction = g[7].takeIf { it.isNotEmpty() }?.let { it.take(6).padEnd(6, '0').toLong() } ?: 0L
    val zone = g[8]
    val offset = if (zone.isEmpty() || zone == "Z" || zone == "z") {
        0L
    } else {
        (if (zone.startsWith('-')) -1 else 1) * (g[9].toLong() * 3_600 + g[10].toLong() * 60)
    }
    return (seconds - offset) * 1_000_000 + fraction
}

/** The days from 1970-01-01 to the proleptic Gregorian [year]-[month]-[day]. */
private fun daysFromCivil(year: Long, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yearOfEra = y - era * 400
    val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097 + dayOfEra - 719_468
}

private val PROGRAM_DATE_TIME = Regex(
    """(-?\d{4,})-(\d{2})-(\d{2})[Tt ](\d{2}):(\d{2}):(\d{2})(?:[.,](\d+))?(Z|z|[+-](\d{2}):?(\d{2}))?""",
)

/**
 * Where the finished media playlist [text] asks playback to start, in microseconds, from its
 * `EXT-X-START` (#627), or null. A negative `TIME-OFFSET` counts back from the end, and one past
 * either end stops there. A live playlist gives null: FFmpeg applies the tag to it with
 * `prefer_x_start`, and only to it, so a finished one started at zero. A [master] may name the
 * start for every playlist it lists, and the media playlist's own tag wins.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsSuggestedStartUs(text: String, master: String? = null): Long? {
    if (text.lineSequence().none { it.trim() == "#EXT-X-ENDLIST" }) return null
    fun tagOf(playlist: String) = playlist.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("#EXT-X-START:") }
    val tag = tagOf(text) ?: master?.let(::tagOf) ?: return null
    val offset = tag.removePrefix("#EXT-X-START:").split(',')
        .map { it.trim() }
        .firstOrNull { it.startsWith("TIME-OFFSET=") }
        ?.removePrefix("TIME-OFFSET=")?.toDoubleOrNull()
        ?.takeIf { it.isFinite() } ?: return null
    val totalSeconds = text.lineSequence().map { it.trim() }
        .filter { it.startsWith("#EXTINF:") }
        .sumOf { it.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0 }
    val seconds = (if (offset < 0) totalSeconds + offset else offset).coerceIn(0.0, totalSeconds)
    return (seconds * 1_000_000).toLong()
}

/**
 * The refusal of an HLS playlist protected by digital rights management, or null for one this
 * player plays (#624). A key line refuses when its method is `SAMPLE-AES-CTR`, which FFmpeg reads
 * as no encryption at all, when its `KEYFORMAT` is not `identity`, as Widevine, PlayReady and
 * FairPlay write theirs, or when its key is at an address of another kind than http, https or
 * data, as FairPlay's `skd:` is. FFmpeg keeps the last key line of a segment whatever its format, so
 * one protected line is enough to refuse, even beside one it could read.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsDrmRefusal(text: String, label: String): PlaybackException? {
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (!line.startsWith("#EXT-X-KEY:") && !line.startsWith("#EXT-X-SESSION-KEY:")) continue
        val attributes = parseHlsAttributes(line.substringAfter(':'))
        val system = hlsKeySystem(attributes) ?: continue
        return PlaybackException(PlaybackError.DrmUnsupported(label, system))
    }
    return null
}

/** The digital rights management that a key line with [attributes] is of, or null for one FFmpeg reads as it is written. */
internal fun hlsKeySystem(attributes: Map<String, String>): String? {
    val method = attributes["METHOD"]?.uppercase() ?: return null
    if (method == "NONE") return null
    val format = attributes["KEYFORMAT"]?.trim()?.takeIf { it.isNotEmpty() } ?: "identity"
    val uri = attributes["URI"].orEmpty()
    val scheme = uri.substringBefore(':', "").lowercase().takeIf { ':' in uri && it.all { c -> c.isLetterOrDigit() || c in "+-." } }
    return when {
        !format.equals("identity", ignoreCase = true) -> drmSystemOf(format)
        scheme != null && scheme !in setOf("http", "https", "data") -> if (scheme == "skd") "FairPlay" else "a key at a $scheme: address"
        method == "SAMPLE-AES-CTR" -> "SAMPLE-AES-CTR"
        else -> null
    }
}

/** The protection a `KEYFORMAT` names, by its common name where it has one. */
private fun drmSystemOf(format: String): String = when (format.lowercase()) {
    "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" -> "Widevine"
    "com.apple.streamingkeydelivery" -> "FairPlay"
    "com.microsoft.playready", "urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95" -> "PlayReady"
    else -> format
}
