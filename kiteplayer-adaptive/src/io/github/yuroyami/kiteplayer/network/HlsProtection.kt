@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * How the segments of one HLS media playlist are protected, and the playlist without the key lines
 * of digital rights management, which FFmpeg misreads (#1514).
 *
 * RFC 8216, section 4.3.2.4, lets several `EXT-X-KEY` lines apply to one segment, one for each
 * system that can give its key. FFmpeg keeps the last one whatever it says.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsProtection internal constructor(
    private val lines: List<String>,
    /** The segments in playlist order, with neighbours of the same protection and map as one part. */
    public val parts: List<Part>,
    /** Whether the playlist is finished. */
    public val ended: Boolean,
    /** What stands in for each line of a key group that FFmpeg cannot use, by its index. Null for none. */
    private val replaced: Map<Int, String?>,
    /** The first line of each segment, and where the segment starts. */
    private val starts: List<Pair<Int, Long>> = emptyList(),
    /** The length of all segments together. */
    public val lengthMicros: Long = 0L,
    /** The protection of what follows the last segment, which only the DASH stand-in says (#1522), or null. */
    public val next: Next? = null,
) {
    /** The protected part after a list of segments: its [system], or the id of its key. */
    public class Next internal constructor(public val system: String, public val keyId: String?)

    /** The initialization that an `EXT-X-MAP` names, and whether a key line encrypts it as a file. */
    public class InitMap(public val address: String, public val offset: Long, public val length: Long?, public val encrypted: Boolean) {
        override fun equals(other: Any?): Boolean =
            other is InitMap && address == other.address && offset == other.offset && length == other.length && encrypted == other.encrypted

        override fun hashCode(): Int = 31 * (31 * (31 * address.hashCode() + offset.hashCode()) + length.hashCode()) + encrypted.hashCode()
        override fun toString(): String = "InitMap(address=$address, offset=$offset, length=$length, encrypted=$encrypted)"
    }

    /** Segments one after the other under the same protection and map. */
    public class Part internal constructor(
        /** Where the part starts, from the start of the playlist. */
        public val startMicros: Long,
        /** The system that protects the part, or null for a part that no key line of one covers. */
        public val system: String?,
        /** The key ids that its key lines state, each in 32 lower case hexadecimal digits. */
        public val keyIds: List<String>,
        public val map: InitMap?,
        /** Whether one of its key lines is one that FFmpeg reads as it is written, such as `AES-128`. */
        public val readable: Boolean,
    )

    /** Whether any segment is under a key line of digital rights management. */
    public val declared: Boolean = parts.any { it.system != null }

    /**
     * The playlist as FFmpeg may read it. With [untilMicros], it ends with the last segment that
     * starts before that time, and with [end] it ends whether the server finished it or not.
     */
    public fun playlist(untilMicros: Long? = null, end: Boolean = false): String {
        // The segments of sound and picture differ by a few samples.
        val cut = untilMicros?.let { until -> starts.firstOrNull { it.second >= until - SAME_TIME_MICROS }?.first }
        val out = lines.take(cut ?: lines.size).mapIndexedNotNull { at, line -> if (at in replaced) replaced[at] else line }
        return (if (cut != null || end && !ended) out + "#EXT-X-ENDLIST" else out).joinToString("\n", postfix = "\n")
    }

    private companion object {
        const val SAME_TIME_MICROS = 1_000L
    }
}

/**
 * Reads how the segments of the media playlist [text] are protected, or null for a text with no
 * segment, such as a master. Addresses resolve against [base].
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun readHlsProtection(text: String, base: String): HlsProtection? {
    val lines = hlsLines(text).let { if (it.lastOrNull()?.isEmpty() == true) it.dropLast(1) else it }
    if (lines.none { it.startsWith("#EXT-X-TARGETDURATION") || it.startsWith("#EXTINF") }) return null
    val parts = ArrayList<HlsProtection.Part>()
    val replaced = HashMap<Int, String?>()
    val starts = ArrayList<Pair<Int, Long>>()
    var next: HlsProtection.Next? = null
    // The key lines that apply together, by their index.
    val group = ArrayList<Pair<Int, String>>()
    var groupOpen = false
    var system: String? = null
    var keyIds = emptyList<String>()
    var encrypted = false
    var map: HlsProtection.InitMap? = null
    var mapEnd = 0L
    var micros = 0L
    var duration = 0L
    var firstLine = 0

    fun closeGroup() {
        if (!groupOpen) return
        groupOpen = false
        val all = group.map { (_, line) -> parseHlsAttributes(line.substringAfter(':')) }
        // `NONE` ends whatever a line before it said.
        val from = all.indexOfLast { it["METHOD"].equals("NONE", ignoreCase = true) } + 1
        val read = all.drop(from)
        val usable = read.indexOfLast { hlsKeySystem(it) == null }
        system = read.firstNotNullOfOrNull(::hlsKeySystem)
        keyIds = if (system == null) emptyList() else read.mapNotNull { keyIdOf(it["KEYID"]) }.distinct()
        encrypted = usable >= 0
        if (all.any { hlsKeySystem(it) != null }) {
            group.forEach { (at, _) -> replaced[at] = null }
            replaced[group[0].first] = if (usable >= 0) group[from + usable].second else "#EXT-X-KEY:METHOD=NONE"
        }
        group.clear()
    }

    fun segment(at: Int, length: Long) {
        closeGroup()
        val last = parts.lastOrNull()
        if (last == null || last.system != system || last.keyIds != keyIds || last.map != map || last.readable != encrypted) {
            parts += HlsProtection.Part(micros, system, keyIds, map, encrypted)
        }
        starts += firstLine to micros
        micros += length
        firstLine = at + 1
    }

    for ((at, raw) in lines.withIndex()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> Unit
            line.startsWith("#EXT-X-KEY:") -> {
                groupOpen = true
                group += at to line
            }
            line.startsWith("#EXT-X-MAP:") -> {
                closeGroup()
                val attributes = parseHlsAttributes(line.substringAfter(':'))
                val range = attributes["BYTERANGE"]?.let(::parseHlsByteRange)
                val offset = range?.let { it.second ?: mapEnd } ?: 0L
                if (range != null) mapEnd = offset + range.first
                // An address with a variable in it is known to FFmpeg alone.
                map = attributes["URI"]?.takeUnless { "{$" in it }?.let { HlsProtection.InitMap(Playlists.resolve(base, it), offset, range?.first, encrypted) }
            }
            line.startsWith(STAND_IN_PROTECTED_TAG) ->
                next = parseHlsAttributes(line.substringAfter(':')).let { HlsProtection.Next(it["SYSTEM"].orEmpty(), keyIdOf(it["KEYID"])) }
            line.startsWith("#EXTINF:") ->
                duration = ((line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0) * 1_000_000).toLong()
            // The parts of a segment come before it, and count no time of their own.
            line.startsWith("#EXT-X-PART:") || line.startsWith("#EXT-X-PRELOAD-HINT:") -> segment(at, 0L)
            line.startsWith("#") -> Unit
            else -> {
                segment(at, duration)
                duration = 0L
            }
        }
    }
    // Key lines after the last segment cover the next reload's.
    closeGroup()
    return HlsProtection(lines, parts, lines.any { it.trim() == "#EXT-X-ENDLIST" }, replaced, starts, micros, next)
}

/** The master playlist [text] without the `EXT-X-SESSION-KEY` lines of digital rights management. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun withoutProtectedSessionKeys(text: String): String =
    hlsLines(text).filterNot { line ->
        line.startsWith("#EXT-X-SESSION-KEY:") && hlsKeySystem(parseHlsAttributes(line.substringAfter(':'))) != null
    }.joinToString("\n")

/** The key id that a `KEYID` attribute states in hexadecimal digits, or null for none. */
private fun keyIdOf(value: String?): String? =
    value?.lowercase()?.removePrefix("0x")?.replace("-", "")?.takeIf { id -> id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' } }
