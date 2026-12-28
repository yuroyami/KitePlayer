@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.network.dash.DashResponseTooLargeException
import io.github.yuroyami.kiteplayer.network.dash.DashSubtitles
import io.github.yuroyami.kiteplayer.network.dash.Ttml
import io.github.yuroyami.kiteplayer.network.dash.readAllBounded
import io.github.yuroyami.kiteplayer.network.dash.shownUri
import io.github.yuroyami.kiteplayer.network.dash.webVtt
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * TTML subtitles in HLS (#439). FFmpeg's HLS reader opens every subtitle rendition with its WebVTT
 * reader, whatever the segments hold, so an IMSC rendition, TTML in fragmented MP4 (`stpp`), shows
 * nothing. This reader stands in front of an HLS master playlist whose variants name `stpp` among
 * their codecs, as RFC 8216 asks of a stream with IMSC subtitles, and serves each such rendition as
 * WebVTT, through the converter the DASH path uses (#402), so the text, the line breaks, italic,
 * bold and underline come out the same.
 *
 * The rendition's playlist reaches FFmpeg with each segment named under this reader's own host and
 * its initialization and byte ranges gone, which a WebVTT reader cannot take; every other tag, the
 * durations and the live window included, stays. Each segment is then read with its range and its
 * initialization, and served as WebVTT at the times of its own track, which is the timeline the
 * picture of a fragmented MP4 stream is on. A segment of TTML text, or one that is already WebVTT,
 * is served as well. Everything else, and every playlist that is not such a rendition, opens
 * through [upstream] as it would without this reader.
 */
internal class HlsTtmlMediaIo(
    private val upstream: MediaIo,
    /** The addresses of the renditions to serve as WebVTT, resolved against the master's. */
    private val renditions: Set<String>,
) : MediaIo by upstream, DownloadedMedia {

    override val isDownloaded: Boolean get() = (upstream as? DownloadedMedia)?.isDownloaded == true

    private val lock = Mutex()

    /** The segments named under this reader's host, by the address they are named under. */
    private val segments = LinkedHashMap<String, Segment>()

    /** The address each segment of a rendition is named under, so a reload names it the same. */
    private val addresses = HashMap<Segment, String>()

    /**
     * The number in the next new address. It only goes up: numbered by the size of [addresses],
     * which eviction holds still, a new segment took the address of one still listed, and FFmpeg
     * read its cues in place of the older one's (#618).
     */
    private var nextAddress = 0L

    /** The initializations read, by address and range. */
    private val inits = HashMap<String, ByteArray>()

    private data class Segment(
        val url: String,
        val range: LongRange?,
        val initUrl: String?,
        val initRange: LongRange?,
        /** How the segment is encrypted, null for not at all (#742). */
        val key: SegmentKey? = null,
        /** How its initialization is: the key in force where the playlist names it, as FFmpeg's HLS reader takes it. */
        val initKey: SegmentKey? = null,
    )

    /**
     * The `EXT-X-KEY` a segment falls under: its method, its key's address, and the IV, in hex,
     * either the tag's own or the segment's media sequence number, as RFC 8216, 5.2, makes it.
     */
    private data class SegmentKey(val method: String, val url: String?, val ivHex: String)

    /** The keys fetched, by address. */
    private val keys = HashMap<String, ByteArray>()

    override suspend fun openRelated(uri: String): MediaIo? {
        if (uri in renditions) return playlist(uri)
        lock.withLock { segments[uri] }?.let { segment -> return MemoryReader(cuesOf(segment).encodeToByteArray(), uri, WEBVTT_TYPE) }
        if (uri.substringAfter("://").substringBefore('/').equals(HOST, ignoreCase = true)) return null
        return upstream.openRelated(uri)
    }

    /** The rendition's playlist at [uri], its segments named under this reader's host. */
    private suspend fun playlist(uri: String): MediaIo {
        val io = upstream.openRelated(uri) ?: throw IllegalStateException("${shownUri(uri)} could not be opened")
        val text = try {
            readAllBounded(io, MAX_PLAYLIST_BYTES, "the subtitle playlist at ${shownUri(uri)}").decodeToString()
        } finally {
            io.close()
        }
        val base = io.location ?: uri
        val out = StringBuilder()
        var init: Pair<String, LongRange?>? = null
        var initKey: SegmentKey? = null
        // The key the segments fall under, and the media sequence number of the next one (#742).
        var keyMethod: String? = null
        var keyUrl: String? = null
        var keyIv: String? = null
        var sequence = 0L
        // The next segment's byte range: its length, and its offset when the tag states one.
        var range: Pair<Long, Long?>? = null
        // Where the next byte range of each file starts when the tag leaves its offset out.
        val nextOffset = HashMap<String, Long>()
        // The addresses this playlist names.
        val listed = HashSet<String>()
        lock.withLock {
            for (raw in text.removePrefix("﻿").split('\n')) {
                val line = raw.removeSuffix("\r")
                when {
                    line.startsWith("#EXT-X-MAP:") -> {
                        val attributes = parseHlsAttributes(line.substringAfter(':'))
                        // A key before the map encrypts the initialization too (RFC 8216, 4.3.2.4).
                        initKey = keyMethod?.let { method -> SegmentKey(method, keyUrl, keyIv ?: sequence.toString(16).padStart(32, '0')) }
                        init = attributes["URI"]?.let { reference ->
                            // An initialization's range with no offset starts at the file's first byte.
                            Playlists.resolve(base, reference) to attributes["BYTERANGE"]?.let(::parseHlsByteRange)?.let { (length, offset) ->
                                (offset ?: 0L) until (offset ?: 0L) + length
                            }
                        }
                    }
                    line.startsWith("#EXT-X-BYTERANGE:") -> range = parseHlsByteRange(line.substringAfter(':'))
                    line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                        sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                        out.append(line).append('\n')
                    }
                    // The segments are served decrypted as WebVTT, so FFmpeg must not see a key:
                    // it would decrypt the plain text a second time.
                    line.startsWith("#EXT-X-KEY:") -> {
                        val attributes = parseHlsAttributes(line.substringAfter(':'))
                        keyMethod = attributes["METHOD"]?.uppercase()?.takeUnless { it == "NONE" }
                        keyUrl = attributes["URI"]?.let { Playlists.resolve(base, it) }
                        keyIv = attributes["IV"]?.removePrefix("0x")?.removePrefix("0X")
                    }
                    line.isNotBlank() && !line.startsWith("#") -> {
                        val url = Playlists.resolve(base, line.trim())
                        // A range with no offset follows the one before it in the same file.
                        val wanted = range?.let { (length, offset) ->
                            val start = offset ?: nextOffset[url] ?: 0L
                            start until start + length
                        }
                        wanted?.let { nextOffset[url] = it.last + 1 }
                        val key = keyMethod?.let { method ->
                            SegmentKey(method, keyUrl, keyIv ?: sequence.toString(16).padStart(32, '0'))
                        }
                        sequence++
                        val segment = Segment(url, wanted, init?.first, init?.second, key, initKey)
                        val address = addresses.getOrPut(segment) { "https://$HOST/${nextAddress++}.vtt" }
                        segments[address] = segment
                        listed += address
                        out.append(address).append('\n')
                        range = null
                    }
                    else -> out.append(line).append('\n')
                }
            }
            // The oldest segments go first, and never one this playlist names: nothing reloads a
            // playlist that has ended, so a long one would lose the addresses of its first segments.
            val named = segments.entries.iterator()
            while (segments.size > MAX_SEGMENTS && named.hasNext()) {
                val (address, segment) = named.next()
                if (address in listed) continue
                named.remove()
                addresses.remove(segment)
            }
        }
        return MemoryReader(out.toString().encodeToByteArray(), base, HLS_TYPE)
    }

    /** [segment] as WebVTT. */
    private suspend fun cuesOf(segment: Segment): String {
        // A method this reader cannot decrypt, SAMPLE-AES among them, gives no cues rather than
        // parsing ciphertext as TTML, which failed as "not a well formed TTML document" (#742).
        if (segment.key != null && segment.key.method != "AES-128") return "WEBVTT\n\n"
        val bytes = decrypted(read(segment.url, segment.range, MAX_SEGMENT_BYTES), segment.key)
        if (looksLikeWebVtt(bytes)) return bytes.decodeToString().let { WebVttParser.carrying(it) ?: it }
        val cues = if (looksLikeMp4(bytes)) {
            val initUrl = segment.initUrl ?: throw IllegalStateException("the MP4 subtitle segment ${shownUri(segment.url)} names no initialization")
            DashSubtitles.mp4Cues(initOf(initUrl, segment.initRange, segment.initKey), bytes)
        } else {
            Ttml.cues(bytes.decodeToString())
        }
        return webVtt(cues)
    }

    /** [bytes] decrypted under [key], or as they are when the segment has none. */
    private suspend fun decrypted(bytes: ByteArray, key: SegmentKey?): ByteArray {
        key ?: return bytes
        val address = key.url ?: throw IllegalStateException("an AES-128 subtitle key names no URI")
        val secret = lock.withLock { keys[address] } ?: read(address, null, MAX_KEY_BYTES).also { fetched ->
            require(fetched.size == KEY_BYTES) { "the subtitle key at ${shownUri(address)} is ${fetched.size} bytes, not $KEY_BYTES" }
            lock.withLock { keys[address] = fetched }
        }
        val iv = ByteArray(KEY_BYTES) { i -> key.ivHex.padStart(32, '0').takeLast(32).substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return Aes128Cbc.decrypt(bytes, secret, iv)
    }

    /** The initialization at [url], decrypted under [segmentKey], the key in force where the playlist names it. */
    private suspend fun initOf(url: String, range: LongRange?, segmentKey: SegmentKey? = null): ByteArray {
        val key = "$url#$range#${segmentKey?.ivHex}"
        lock.withLock { inits[key] }?.let { return it }
        val bytes = decrypted(read(url, range, MAX_SEGMENT_BYTES), segmentKey)
        lock.withLock {
            if (inits.size >= MAX_INITS) inits.clear()
            inits[key] = bytes
        }
        return bytes
    }

    /** The bytes of [url], or of its [range] of it, at most [limit] of them. */
    private suspend fun read(url: String, range: LongRange?, limit: Long): ByteArray {
        val wanted = range?.let { it.last - it.first + 1 }
        if (wanted != null && wanted > limit) throw IllegalStateException("${shownUri(url)} asks for $wanted bytes, and the ceiling is $limit")
        // A ranged segment asks for its range with its first request (#619).
        val opened = if (range == null) upstream.openRelated(url) else upstream.openRelated(url, range.first, wanted)
        val io = opened ?: throw IllegalStateException("${shownUri(url)} could not be opened")
        try {
            if (range == null || wanted == null) return readAllBounded(io, limit, "the subtitle segment at ${shownUri(url)}")
            val out = ByteArray(wanted.toInt())
            var filled = 0
            while (filled < out.size) {
                val count = io.read(out, filled, out.size - filled)
                if (count < 0) break
                filled += count
            }
            return if (filled == out.size) out else out.copyOf(filled)
        } finally {
            io.close()
        }
    }

    /** A playlist or a segment served from memory, at [location]. */
    internal class MemoryReader(private val bytes: ByteArray, override val location: String, override val contentType: String) : MediaIo {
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

        override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {}

        override fun close() {}
    }

    internal companion object {
        /** The host this reader names converted segments under, which no network has. */
        const val HOST: String = "kite-hls-subtitles.invalid"

        private const val HLS_TYPE = "application/vnd.apple.mpegurl"
        const val WEBVTT_TYPE: String = "text/vtt"
        private const val MAX_PLAYLIST_BYTES = 4L * 1024 * 1024
        private const val MAX_SEGMENT_BYTES = 4L * 1024 * 1024
        /** How many segments the reader keeps named beyond those the last playlist it served names. */
        const val MAX_SEGMENTS: Int = 8192
        private const val MAX_INITS = 64

        /** An AES-128 key is 16 bytes, and a key file holds nothing else. */
        private const val KEY_BYTES = 16
        private const val MAX_KEY_BYTES = 1024L

        /** The most bytes of a master playlist read to decide, which any master fits. */
        const val MAX_MASTER_BYTES: Int = 512 * 1024

        /**
         * The reader for [io] when it answers with an HLS master playlist whose variants name
         * `stpp`, or that has other subtitles, or null, when [io] then reads on from its first byte as before. Only a response
         * that says it is HLS, by its type or its address, is looked at.
         */
        suspend fun readerIfTtml(io: MediaIo, peek: suspend (bytes: Int) -> ByteArray): MediaIo? {
            val location = io.location ?: return null
            if (!declaredHls(io.contentType, location)) return null
            val head = peek(MAX_MASTER_BYTES + 1)
            if (head.size > MAX_MASTER_BYTES) return null
            val renditions = ttmlRenditions(head.decodeToString(), location)
            if (renditions.isEmpty()) {
                val captions = head.decodeToString().lineSequence().any { it.startsWith("#EXT-X-MEDIA:") && parseHlsAttributes(it.substringAfter(':'))["TYPE"] == "SUBTITLES" }
                return if (captions) HlsWebVttMediaIo(io) else null
            }
            KiteLog.log("KiteHls", "${renditions.size} TTML subtitle rendition(s) of ${shownUri(location)} are served as WebVTT")
            return HlsTtmlMediaIo(io, renditions)
        }

        /**
         * The addresses of the subtitle renditions of [master] that are TTML, resolved against
         * [base]: those of every group that a variant naming `stpp` among its codecs names.
         */
        fun ttmlRenditions(master: String, base: String): Set<String> {
            val lines = master.removePrefix("﻿").split('\n').map { it.removeSuffix("\r") }
            val groups = lines.filter { it.startsWith("#EXT-X-STREAM-INF:") }
                .map { parseHlsAttributes(it.substringAfter(':')) }
                .filter { variant -> variant["CODECS"].orEmpty().split(',').any { it.trim().lowercase().startsWith("stpp") } }
                .mapNotNull { it["SUBTITLES"] }
                .toSet()
            if (groups.isEmpty()) return emptySet()
            return lines.filter { it.startsWith("#EXT-X-MEDIA:") }
                .map { parseHlsAttributes(it.substringAfter(':')) }
                .filter { it["TYPE"] == "SUBTITLES" && it["GROUP-ID"] in groups }
                .mapNotNull { rendition -> rendition["URI"]?.let { Playlists.resolve(base, it) } }
                .toSet()
        }

        /** True when a response says it is an HLS playlist, by its type or by an address ending in `.m3u8`. */
        fun declaredHls(contentType: String?, address: String): Boolean {
            val type = contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type == HLS_TYPE || type == "application/x-mpegurl" || type == "audio/mpegurl" || type == "audio/x-mpegurl") return true
            val path = address.substringBefore('#').substringBefore('?').lowercase()
            return path.endsWith(".m3u8")
        }

        fun looksLikeWebVtt(bytes: ByteArray): Boolean =
            bytes.decodeToString(0, minOf(bytes.size, 16)).removePrefix("﻿").startsWith("WEBVTT")

        /** True when [bytes] start with an MP4 box of a kind a segment starts with. */
        private fun looksLikeMp4(bytes: ByteArray): Boolean {
            if (bytes.size < 8) return false
            val type = bytes.decodeToString(4, 8)
            return type == "styp" || type == "moof" || type == "ftyp" || type == "sidx" || type == "emsg" || type == "prft"
        }
    }
}

/**
 * The WebVTT subtitles of an HLS stream with what FFmpeg's reader drops (#1641): it reads the cues of a segment
 * and none of its `STYLE` and `REGION` blocks, so each cue they change goes on whole beside its settings.
 * Everything else opens through [upstream] as it is.
 */
internal class HlsWebVttMediaIo(private val upstream: MediaIo) : MediaIo by upstream, DownloadedMedia {

    override val isDownloaded: Boolean get() = (upstream as? DownloadedMedia)?.isDownloaded == true

    override suspend fun openRelated(uri: String): MediaIo? {
        val io = upstream.openRelated(uri) ?: return null
        return webVttWithBlocks(io, uri) { upstream.openRelated(uri) }
    }
}

/**
 * [io], the whole answer of [uri], or when that is WebVTT with `STYLE` or `REGION` blocks, a reader whose cues carry
 * what the blocks say. [reopen] opens the address again when it holds more than any segment does.
 */
internal suspend fun webVttWithBlocks(io: MediaIo, uri: String, reopen: suspend () -> MediaIo?): MediaIo? {
    val path = uri.substringBefore('#').substringBefore('?').lowercase()
    val webVtt = io.contentType?.substringBefore(';')?.trim()?.lowercase() == HlsTtmlMediaIo.WEBVTT_TYPE ||
        path.endsWith(".vtt") || path.endsWith(".webvtt")
    val size = io.size
    if (!webVtt || size != null && size > MAX_WEBVTT_BYTES) return io
    val bytes = try {
        readAllBounded(io, MAX_WEBVTT_BYTES, "the subtitle segment at ${shownUri(uri)}")
    } catch (_: DashResponseTooLargeException) {
        // Far longer than any segment, so it plays as it is.
        return reopen()
    } finally {
        io.close()
    }
    val text = if (HlsTtmlMediaIo.looksLikeWebVtt(bytes)) WebVttParser.carrying(bytes.decodeToString()) else null
    return HlsTtmlMediaIo.MemoryReader(text?.encodeToByteArray() ?: bytes, io.location ?: uri, io.contentType ?: HlsTtmlMediaIo.WEBVTT_TYPE)
}

private const val MAX_WEBVTT_BYTES = 4L * 1024 * 1024

/**
 * The door to the reader that serves the TTML subtitles of an HLS stream as WebVTT (#439), for a
 * transport: `kiteplayer-network` asks it about every reader it opens. The `peek` a transport
 * gives reads the start of the answer, which its reader then keeps for the backend.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@io.github.yuroyami.kiteplayer.KitePlayerInternalApi
public object HlsTtml {
    /** True when a response says it is an HLS playlist, by its type or by an address ending in `.m3u8`. */
    public fun declaredHls(contentType: String?, address: String): Boolean = HlsTtmlMediaIo.declaredHls(contentType, address)

    /** The reader that serves the subtitles of the master playlist [io] answers with as WebVTT the player reads whole, or null. */
    public suspend fun readerIfTtml(io: MediaIo, peek: suspend (bytes: Int) -> ByteArray): MediaIo? =
        HlsTtmlMediaIo.readerIfTtml(io, peek)
}
