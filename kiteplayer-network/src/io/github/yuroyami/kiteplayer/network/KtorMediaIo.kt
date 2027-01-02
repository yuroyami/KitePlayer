@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SourceFailure
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.SourceRefusal
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import io.github.yuroyami.kiteplayer.spi.currentCmcdSession
import io.github.yuroyami.kiteplayer.spi.currentItemKeys
import io.github.yuroyami.kiteplayer.spi.currentLiveItem
import io.github.yuroyami.kiteplayer.spi.currentWantedBytes
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.fromHttpToGmtDate
import io.ktor.util.AttributeKey
import io.ktor.util.Attributes
import io.ktor.util.encodeBase64
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.close
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Media bytes over http and https through Ktor (the Ktor half): the engine's
 * FFmpeg profile deliberately vendors no TLS backend, so THIS is how https plays, with the OS
 * supplying TLS through the platform engine (OkHttp on Android and the JVM, NSURLSession on
 * Apple).
 *
 * Seekability is the server's Range support, probed once at [open] with a `bytes=0-` request:
 * a 206 answer means ranged reads work and the total size comes from Content-Range; a 200
 * answer that offers `Accept-Ranges: bytes` and states its size is taken at its word and can seek
 * too (#870); any other 200 means a forward-only stream sized by Content-Length when present. A seek reopens the
 * stream at the target with one ranged request; the engine's byte cache above this reader is
 * what makes small seek-backs free.
 *
 * The reader asks for plain bytes, because a range of a compressed copy means nothing to it. A
 * server that has only a compressed copy sends that all the same: it is read decoded from its
 * start, with no size and no seeking. OkHttp leaves the decoding to the reader, which knows gzip and
 * names any other coding when it refuses it; the other engines decode by themselves (#1104).
 *
 * Threading is [MediaIo]'s own contract: demux worker only, one call at a time. The streaming
 * body rides its own coroutine writing into a bounded pipe, so memory stays flat however far
 * the server runs ahead.
 *
 * Every wait has a limit from [HttpReaderPolicy]: the connection and the response headers of each
 * request, a seek's included, and the next bytes of a response that has started. A wait that
 * passes its limit fails with [KtorMediaIoException].
 *
 * A read that fails, times out or meets a response that ended early reconnects, with a `Range`
 * request at the byte it reached, after a backoff. The answer must start at that byte and belong
 * to the same file: the request carries `If-Range` with the entity tag of the first response, and
 * a changed tag or total size fails the read. Each reconnect is reported through [setWarningSink]
 * as [PlaybackWarning.SourceReconnecting]. A reader whose server has no ranges can start again
 * only before its first byte.
 *
 * A live stream is the exception (#508): an internet radio station's answer, with no length and no
 * ranges, from a Shoutcast or Icecast server, which says so with its `icy-` and `ice-` headers.
 * Such a server closes a listener's connection as a matter of course, when a paused player has
 * stopped reading, when its encoder restarts or when a load balancer moves the listener, so the end
 * of the body is a drop rather than the end of the media. The reader then connects again with a
 * plain request, under the same limit and backoff, and the new answer continues from the live
 * edge: an MP3 or AAC decoder finds its next frame by itself. Icecast answers 404 while a station's
 * encoder connects again, so 404 and 410 are tried again too, and a station that still answers
 * them once the reconnects are spent has ended: the stream ends there. A response with no length and no
 * ranges but none of those headers ends where its body ends, because a media server that encodes
 * a song as it sends it answers the same way, and asking it again would play the song again.
 *
 * [openRelated] opens the other addresses that the media names, such as the segments of an HLS
 * playlist, as readers of their own on the same client. Only http and https addresses open. The
 * item's own headers go only to the scheme, host and port of the item's address, because the
 * addresses come from the media. Headers that a [KtorMediaIoResolver] adds by default go to every
 * address. An open that times out, fails to connect or meets a server error tries again after a
 * backoff, as a read does.
 *
 * A redirect follows the same rule. A request that a redirect moves to another scheme, host or port
 * loses the item's own headers, and they stay off if a later redirect comes back. A move from http
 * to https on the same host and the default ports keeps them, and so does a redirect on one server.
 * In a browser, the browser follows redirects and applies its own rules.
 */
public class KtorMediaIo private constructor(
    private val client: HttpClient,
    private val ownsClient: Boolean,
    /** The address this reader asked for, without a login it carried. */
    internal val uri: String,
    /** The headers this reader sends, a login from its address included. */
    internal val requestHeaders: Map<String, String>,
    /** The headers a related reader gets: the defaults on every address, the rest on the item's own. */
    internal val related: RelatedRequests,
    size: Long?,
    override val seekable: Boolean,
    override val location: String,
    override val contentType: String?,
    /** The strong entity tag of the first response, or null. Every ranged request asks for it. */
    internal val entityTag: String?,
    /** The `Date` header of the first response, which a live DASH clock can read (#404), or null. */
    internal val date: String?,
    /** True for a live radio stream, whose server closing the body is a drop and not an end (#508). */
    internal val live: Boolean,
    firstBody: ByteReadChannel?,
    firstJob: Job?,
    private val scope: CoroutineScope,
    private val policy: HttpReaderPolicy,
    /** Where a redirect of any request of this reader may lead, or null for Ktor's own rules. */
    private val redirects: RedirectRule?,
    /** How fast the network delivered this reader's bytes, shared with every reader it opened. */
    private val meter: DownloadMeter,
    /** How many audio bytes the station puts between two title blocks, or null for no blocks (#423). */
    icyInterval: Int?,
    /** The station's own `icy-` headers, its name and genre, reported with the first read. */
    stationTags: Map<String, String>,
    /** The segment store of this item's open and what its playlists named (#547), or null for no store. */
    private val reuse: SegmentReuse? = null,
    /** This reader's entry in the store, when its address is a segment the store keeps. */
    stored: StoredSpans? = null,
    /** The `Last-Modified` of the first response. For a stored resource with no entity tag it guards the ranged requests. */
    internal val lastModified: String? = null,
    /** The byte the first response starts at, past zero for a reader opened at an offset (#619). */
    startsAt: Long = 0L,
    /** Where the first response ends when it is a part of the file, exclusive, or null for the end. */
    firstBodyEnd: Long? = null,
    /** True when the open's 200 offered byte ranges and no ranged read has proved them yet (#870). */
    private var rangesUnproven: Boolean = false,
    /** True when the server sends a file in parts and hides where each one ends in the file (#1782). */
    private val hiddenParts: Boolean = false,
    /** True when the server sent the whole file and offers no part of it (#1800). */
    override val isForwardOnlyFile: Boolean = false,
) : MediaIo, DownloadedMedia {

    /** This reader's entry in the segment store, or null. A file that turns out to grow has none. */
    private var stored: StoredSpans? = stored

    /** Where the current response reaches bytes that the store holds already (#1580). */
    private var storedAgainAt = Long.MAX_VALUE
    private var storedAgainFor: ByteReadChannel? = null

    /** What the store reported before anybody listened. */
    private var earlyWarnings: List<PlaybackWarning> = emptyList()

    /** The file's size, which only a file that is still being written moves, see [followGrowth]. */
    @Volatile
    override var size: Long? = size
        private set

    /** True for a file that is still being written, whose end the server is asked about again (#1482). */
    private var growing = false

    /** When the server was last asked for bytes past the end, and had none. */
    private var lastLook: TimeMark? = null

    /** Whether this reader answers from what was downloaded (#680), which a manifest never does out of the segment store. */
    override val isDownloaded: Boolean get() = stored?.isFile == false && related.downloads != null

    /** The byte the first response began at. A server that ignored the range it was asked for began at zero. */
    internal val firstByte: Long = startsAt

    /** Finds the segments an HLS playlist names as its bytes pass. A stored segment is never a playlist. */
    private val names: PlaylistNames? =
        if (reuse != null && stored?.isFile != false && startsAt == 0L) PlaylistNames(reuse, listOf(uri, location).distinct()) else null

    /** Learns what the addresses of an HLS playlist are as its bytes pass (#1578). */
    private val listed: PlaylistText? =
        related.cmcd?.takeIf { startsAt == 0L }?.let { cmcd -> PlaylistText { text -> cmcd.playlist(uri, location, text) } }

    /** What a DASH or Smooth reader made from this one tells of its addresses, or null when nobody asks (#1578). */
    internal val notes: RequestNotes? get() = related.cmcd

    /** True when this reader's open keeps segments in a store, so an address may be opened as one. */
    internal val keepsSegments: Boolean get() = reuse?.usable == true

    /** The song titles of the current response, or null when the server sends no title blocks. */
    private var icy: IcyTitles? = icyInterval?.let(::IcyTitles)

    /** The station's headers, until the first read hands them over. */
    private var stationPending: Map<String, String>? = stationTags.takeIf { it.isNotEmpty() }

    /** The block interval the last response of [openAt] named, written before it is awaited. */
    private var answeredInterval: Int? = null

    // What messages name instead of the URI, whose query may carry a signature (#241).
    private val shown = shownUri(uri)

    private var position = startsAt
    private var warningSink: (PlaybackWarning) -> Unit = {}
    private var body: ByteReadChannel? = firstBody
    private var bodyJob: Job? = firstJob
    private var bodyPosition = startsAt

    /** The first response, while the reads look at the index near the end of the file (#1846). */
    private var held: HeldResponse? = null

    /** Whether [body] is still the first response, the only one that is ever held. */
    private var onFirstBody = firstBody != null

    /** The end of a response that is a part of the file; reading on past it asks again (#619, #1782). */
    private var rangeEnd: Long? = firstBodyEnd

    /**
     * Set by [close] and checked by every entry point.
     *
     * [close] cancels the scope. A read after that reached [openAt], whose `scope.launch` body
     * therefore never ran, so nothing ever wrote to the pipe and `readAvailable` suspended FOR
     * EVER: a hang with no error, no timeout and no thread to blame. Refusing typed is the only
     * honest answer, and it is the one a caller can see.
     */
    private var closed = false

    /** Grows each time a read asks the server again, so that a live stream's reader sees the seam. */
    internal var connections = 0
        private set

    /** True for a playlist or a manifest, which ends even when its item says that it is live (#1893). */
    private var isText = false

    /** When this reader last received a byte, or opened, for [HttpReaderPolicy.reconnectFor]. */
    private var lastBytes = TimeSource.Monotonic.markNow()

    /** The bytes [peek] read, which the reads give back before any other. Null once they are given back or a seek drops them. */
    private var peeked: ByteArray? = null
    private var peekedAt = 0

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw KtorMediaIoException("read after close")
        if (length <= 0) return 0
        peeked?.let { head ->
            val count = minOf(length, head.size - peekedAt)
            head.copyInto(into, offset, peekedAt, peekedAt + count)
            peekedAt += count
            if (peekedAt == head.size) peeked = null
            if (count > 0) return count
        }
        var reconnects = 0
        while (true) {
            val failure = try {
                val read = readOnce(into, offset, length)
                if (read > 0) lastBytes = TimeSource.Monotonic.markNow()
                return read
            } catch (failure: Throwable) {
                // The caller's own cancellation ends the read. Anything else is the connection's.
                currentCoroutineContext().ensureActive()
                failure.inOwnWords(shown, redirects).orRefusedByBrowser(location)
            }
            // A closed client answers no request, so a wait for it helps nobody (#1336).
            if (closed || !client.isActive || !policy.mayReconnect(reconnects, lastBytes.elapsedNow()) || !canResumeAfter(failure)) {
                // A station still gone once the reconnects are spent has ended.
                if (failure is KtorMediaIoException && failure.streamEnded && related.saysLive(uri) != true) return -1
                throw failure.orNoNetwork(location)
            }
            val wait = policy.waitBefore(reconnects + 1, lastBytes.elapsedNow(), failure)
            reconnects++
            connections++
            dropBody()
            warningSink(
                PlaybackWarning.SourceReconnecting(position, reconnects, failure.message ?: failure.toString()),
            )
            delay(wait)
        }
    }

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        warningSink = sink
        stored?.reportTo(sink)
        earlyWarnings.also { earlyWarnings = emptyList() }.forEach(sink)
    }

    /**
     * How fast the network delivered the bytes of this reader and of every reader it opened. Only
     * the time a response waits for the network counts, from the request to the bytes, and a
     * response stops counting once it has waited for the player to read.
     */
    override fun networkBitsPerSecond(): Long? = meter.bitsPerSecond()

    /**
     * A new reader for [uri] on this reader's client, or null when [uri] is not http or https.
     * The reader reports through this reader's warning sink, and the caller closes it.
     */
    override suspend fun openRelated(uri: String): MediaIo? = openRelated(uri, redirects)

    /**
     * A reader of [uri] whose first request asks for the bytes from [offset], [length] of them
     * when known, so a byte range segment costs one request rather than a probe from byte 0 and a
     * second request at the first read (#619). An address the segment store keeps is opened whole
     * and positioned, because the store holds whole responses. A server that ignores the range
     * answers from byte 0, and the reader then seeks as before.
     */
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? =
        openRelatedAt(uri, redirects, offset, length)

    /** [openRelated] at [offset] with every redirect checked by [rule], as the DASH door opens a range (#619). */
    internal suspend fun openRelatedAt(uri: String, rule: RedirectRule?, offset: Long, length: Long?): KtorMediaIo? {
        if (closed) throw KtorMediaIoException("openRelated after close on $shown")
        if (!uri.isHttpUri()) return null
        // The store holds whole responses, so an address it keeps opens whole and is positioned.
        val whole = (offset == 0L && length == null) || keeperFor(uri, segment = false) != null
        val opened = if (whole) {
            openRelated(uri, rule)
        } else {
            openRelated(uri, rule, from = offset, until = length?.takeIf { it > 0 }?.let { offset + it - 1 })
        } ?: return null
        return opened.positionedAt(offset)
    }

    /** This reader at [offset]: a server that ignored the range answered from byte 0, so it seeks. */
    private suspend fun positionedAt(offset: Long): KtorMediaIo {
        if (position == offset) return this
        try {
            seek(offset)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
        return this
    }

    /** The segment store's entry for [uri] when the store keeps it (#547), or null. */
    private fun keeperFor(uri: String, segment: Boolean): SegmentReuse? =
        reuse?.takeIf { it.usable && !it.isKey(uri) && (segment || it.isSegment(uri)) }

    /**
     * [openRelated], with every redirect of the new reader checked by [rule] instead of this
     * reader's own. The DASH door opens a manifest's segments this way when the automatic
     * transport found the manifest (#400).
     */
    internal suspend fun openRelated(
        uri: String,
        rule: RedirectRule?,
        segment: Boolean = false,
        /** The first byte to ask for, past zero only with no store (#619). */
        from: Long = 0L,
        /** The last byte to ask for, inclusive, or null for the end. */
        until: Long? = null,
        /** Whether the server may still be writing the resource (#1406). */
        arriving: Boolean = false,
    ): KtorMediaIo? {
        if (closed) throw KtorMediaIoException("openRelated after close on $shown")
        if (!uri.isHttpUri()) return null
        // Only an address that a manifest or a finished playlist named as a segment meets the store (#547).
        val keeps = keeperFor(uri, segment).takeIf { from == 0L && until == null && related.downloads?.mayAnswer(uri) != true }
        val started = TimeSource.Monotonic.markNow()
        var attempts = 0
        while (true) {
            val failure = try {
                val opened = if (keeps != null) {
                    openStored(uri, rule, keeps)
                } else {
                    open(uri, client, ownsClient = false, related.headersFor(uri), related, policy, rule, meter, reuse, from = from, until = until, arriving = arriving)
                }
                return opened.also { it.setWarningSink(warningSink) }
            } catch (failure: Throwable) {
                // The caller's own cancellation ends the open. Anything else is the connection's.
                currentCoroutineContext().ensureActive()
                failure.orRefusedByBrowser(uri, attempts)
            }
            if (closed || !client.isActive || !policy.mayReconnect(attempts, started.elapsedNow()) || !mayOpenAgainAfter(failure, rule)) throw failure.orNoNetwork(uri, attempts)
            val wait = policy.waitBefore(attempts + 1, started.elapsedNow(), failure)
            attempts++
            warningSink(PlaybackWarning.SourceReconnecting(0, attempts, failure.message ?: failure.toString()))
            delay(wait)
        }
    }

    /**
     * A reader of the segment at [uri] that reads what [keeps] holds of it and stores what it
     * reads from the network. A fresh entry answers with no request. A stale one asks the server
     * whether the resource changed, and a 304 keeps its bytes.
     */
    private suspend fun openStored(uri: String, rule: RedirectRule?, keeps: SegmentReuse): KtorMediaIo {
        val login = basicLogin(uri)
        val requested = login?.uri ?: uri
        val headers = related.headersFor(uri).let { own -> login?.let { withLogin(own, it) } ?: own }
        val plan = keeps.plan(requested, headers, sink = warningSink)
            ?: return open(requested, client, ownsClient = false, headers, related, policy, rule, meter, reuse)
        try {
            val fresh = plan.fresh()?.takeIf { record -> mayLeadTo(requested, record.location, rule) }
            if (fresh != null) {
                val spans = plan.spans()
                if (spans != null) return fromStore(requested, headers, rule, fresh, spans)
            }
            return open(requested, client, ownsClient = false, headers, related, policy, rule, meter, reuse, plan)
        } catch (failure: Throwable) {
            plan.abandon()
            throw failure
        }
    }

    /** True when [rule] lets a request for [uri] end at [location], where the stored answer came from. */
    private fun mayLeadTo(uri: String, location: String, rule: RedirectRule?): Boolean =
        rule == null || uri == location || runCatching { rule.check(Url(uri), Url(location)) }.isSuccess

    /** A reader made from the stored [record] alone. It sends a request only for bytes the store lacks. */
    private fun fromStore(
        uri: String,
        headers: Map<String, String>,
        rule: RedirectRule?,
        record: StoredResponse,
        spans: StoredSpans,
    ): KtorMediaIo = storedReader(client, ownsClient = false, uri, headers, related, policy, rule, meter, reuse, record, spans)

    /** Whether the bytes that pass go into the segment store as those of a plain file (#1580). */
    internal val keepsFile: Boolean get() = stored?.let { it.isFile && it.holds } == true

    /** How many bytes from the start of the file the store holds. */
    internal fun storedFromStart(): Long {
        stored?.publish()
        return stored?.heldFromStart() ?: 0L
    }

    /**
     * Reads up to [count] bytes from the start of the file, before any other read, and returns
     * them. The reads that follow give them back first, so looking at the start of a response
     * costs no second request (#400). Fewer come back only when the file is shorter.
     */
    internal suspend fun peek(count: Int): ByteArray {
        check(position == 0L && peeked == null) { "a reader can only peek before its first read" }
        val head = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = read(head, filled, count - filled)
            when {
                read < 0 -> break
                read == 0 -> delay(1)
                else -> filled += read
            }
        }
        val bytes = if (filled == count) head else head.copyOf(filled)
        if (bytes.isNotEmpty()) {
            peeked = bytes
            peekedAt = 0
        }
        return bytes
    }

    /** True when a new attempt may open what [failure] refused: a timeout, a dropped connection or a server error. */
    private fun mayOpenAgainAfter(failure: Throwable, rule: RedirectRule?): Boolean {
        if (failure is KtorMediaIoException && !failure.retryable) return false
        // An offline player's refusal is final: nothing was asked of the network (#680).
        if (failure is PlaybackException) return false
        return rule?.isRefusal(failure) != true
    }

    /** The newest refusal this reader, or one it opened, was answered after the item opened (#453). */
    override fun takeRefusal(): SourceRefusal? = related.takeRefusal()

    /**
     * The tags the last read brought (#423): the station's headers with the first, and then each
     * change of a song's fields, from the title block the read began after.
     */
    override fun takeTags(): Map<String, String>? {
        val station = stationPending
        val song = icy?.take()
        stationPending = null
        return when {
            station == null -> song
            song == null -> station
            else -> station + song
        }
    }

    /** One read from the current response, or from a new one at [position]. */
    private suspend fun readOnce(into: ByteArray, offset: Int, length: Int): Int {
        val knownSize = size
        if (knownSize != null && position >= knownSize) {
            names?.end()
            return if (growing) readPastTheEnd(into, offset, length) else -1
        }
        // The store answers, unless a response already streams from this very byte. Its bytes never
        // reach the meter, so a stored segment cannot raise the measured network rate.
        val kept = stored
        if (kept != null && (body == null || bodyPosition != position || position == storedAgainAt)) {
            val served = kept.read(position, into, offset, length)
            if (served > 0) {
                dropBody()
                position += served
                return served
            }
        }
        val channel = body?.takeIf { bodyPosition == position } ?: resumeHeld(position) ?: openAt(position)
        if (kept?.isFile == true && storedAgainFor !== channel) {
            storedAgainFor = channel
            storedAgainAt = kept.nextRun(position + 1, knownSize ?: Long.MAX_VALUE)
        }
        // A station's title block is taken out where it falls, before the audio after it, so the
        // song it names belongs at this read's first byte (#423).
        val titles = icy
        val room = if (titles == null) {
            if (position < storedAgainAt) minOf(length.toLong(), storedAgainAt - position).toInt() else length
        } else {
            if (titles.untilBlock == 0 && !readTitleBlock(channel, titles)) return endOfBody(knownSize)
            minOf(length, titles.untilBlock)
        }
        // A response that stops sending is a failure, not a wait for ever.
        val patience = patience()
        var pulled = withTimeoutOrNull(patience) { channel.readAvailable(into, offset, room) }
        if (pulled == null) {
            dropBody()
            throw KtorMediaIoException("no bytes for $patience at byte $position", retryable = true)
        }
        if (pulled < 0) {
            // A first response that answered a closed range ends where it was asked to; a read past
            // it asks again from there, which is no dropped connection (#619).
            val end = rangeEnd
            if (end != null && bodyPosition == end && position == end) {
                rangeEnd = null
                dropBody()
                return readOnce(into, offset, length)
            }
            return endOfBody(knownSize)
        }
        // One call gives one segment of the channel's buffer, at most 8 KiB, so take what else is
        // already buffered in the same read, which saves the bridge a round per segment (#649).
        // The block form never suspends: it answers -1 when nothing is buffered.
        while (pulled < room) {
            val at = offset + pulled
            val end = offset + room
            val more = channel.readAvailable(1) { buffer -> buffer.readAtMostTo(into, at, end) }
            if (more <= 0) break
            pulled += more
        }
        titles?.consumed(pulled)
        stored?.wrote(position, into, offset, pulled)
        names?.feed(position, into, offset, pulled)
        listed?.feed(position, into, offset, pulled)
        if (position == 0L) isText = Char(into[offset].toInt() and 0xFF) in TEXT_STARTS
        bodyPosition += pulled
        position += pulled
        if (position == knownSize) {
            stored?.publish()
            names?.end()
            listed?.end()
        }
        return pulled
    }

    /** True as the reader asks for what stands past the last known end. */
    private var looking = false

    /**
     * A file that is still being written has reached the end that the last answer knew. The server is
     * asked for the bytes from there on, at most once in [LOOK_EVERY]. Bytes there are read, and
     * [checkRangedAnswer] takes the new size. A refusal or a lost connection leaves the end as it was,
     * and the player asks again for as long as the item says (#1482).
     */
    private suspend fun readPastTheEnd(into: ByteArray, offset: Int, length: Int): Int {
        if (lastLook?.let { it.elapsedNow() < LOOK_EVERY } == true) return -1
        val before = size
        looking = true
        try {
            openAt(position)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            lastLook = TimeSource.Monotonic.markNow()
            // Another file at the address is no end. The reader says so as it does anywhere else.
            if (failure is KtorMediaIoException && !failure.retryable && !failure.atEnd) throw failure
            return -1
        } finally {
            looking = false
        }
        if (size == before) {
            lastLook = TimeSource.Monotonic.markNow()
            dropBody()
            return -1
        }
        return readOnce(into, offset, length)
    }

    override fun followGrowth() {
        // A response of unknown length already ends where the server ends it, and a stored file is whole.
        if (size == null || live) return
        stored?.let { kept ->
            if (!kept.isFile) return
            // It is another file in a moment, so nothing of it is stored.
            kept.changed()
            stored = null
        }
        if (seekable) growing = true else warningSink(PlaybackWarning.GrowthUnavailable(shown))
    }

    /** What the end of the current response means: the end of the file, or a dropped connection. */
    private fun endOfBody(knownSize: Long?): Int {
        // A response that ends before the declared size is a dropped connection.
        if (knownSize != null && position < knownSize) {
            dropBody()
            throw KtorMediaIoException("the response from $shown ended at byte $position of $knownSize", retryable = true)
        }
        // A live stream has no end of its own, so its server closed the connection (#508).
        if (live && !isText) {
            dropBody()
            throw KtorMediaIoException("the server of the live stream $shown closed it at byte $position", retryable = true)
        }
        names?.end()
        listed?.end()
        return -1
    }

    /**
     * Reads one title block from [channel] into [titles]: its length byte, then sixteen bytes for
     * each it counts. False when the response ended first. A station that stops sending part way
     * through a block is as silent as one that stops between them, and fails the same way.
     */
    private suspend fun readTitleBlock(channel: ByteReadChannel, titles: IcyTitles): Boolean {
        val one = ByteArray(1)
        if (!readExactly(channel, one)) return false
        val block = ByteArray((one[0].toInt() and 0xFF) * 16)
        if (!readExactly(channel, block)) return false
        titles.block(block)
        return true
    }

    /** Fills [into] from [channel], false when the response ended first. */
    private suspend fun readExactly(channel: ByteReadChannel, into: ByteArray): Boolean {
        var filled = 0
        val patience = patience()
        while (filled < into.size) {
            val read = withTimeoutOrNull(patience) { channel.readAvailable(into, filled, into.size - filled) }
            if (read == null) {
                dropBody()
                throw KtorMediaIoException("no bytes for $patience at byte $position", retryable = true)
            }
            if (read < 0) return false
            filled += read
        }
        return true
    }

    /**
     * True when a reconnect may cure [failure]: a timeout, a dropped connection or a server error,
     * at a byte that the server can resume from. Without ranges, only a read that has not reached
     * its first byte can start again, or a live stream, which goes on from wherever it is now.
     */
    private fun canResumeAfter(failure: Throwable): Boolean {
        if (failure is KtorMediaIoException && !failure.retryable) return false
        if (failure is PlaybackException) return false
        if (redirects?.isRefusal(failure) == true) return false
        return resumable
    }

    /** Whether a new request can go on from where the reader stands. */
    private val resumable: Boolean get() = seekable || position == 0L || live

    /**
     * How long a read waits for the next bytes. A response that no new request can go on from is the only one there is,
     * so it is waited for as long as reconnects would go on.
     */
    private fun patience(): Duration = if (resumable) policy.readTimeout else maxOf(policy.readTimeout, policy.reconnectFor)

    override suspend fun seek(position: Long) {
        if (closed) throw KtorMediaIoException("seek after close on $shown")
        // Lazy: the reposition is real at the next read, which reopens only when the current
        // stream is not already there. The engine's cache absorbs most seeks before this.
        this.position = position
        peeked = null
    }

    /** Ends the current response of a file with ranges, so that a long wait keeps no connection. The next read asks again from its place. */
    internal fun letGo() {
        if (seekable && !live && !closed) dropBody()
    }

    /** Idempotent: closing twice is a no-op, and every later read or seek refuses typed. */
    override fun close() {
        if (closed) return
        closed = true
        // The bytes read so far are a whole span, wherever the reader stopped.
        stored?.close()
        body?.cancel()
        bodyJob?.cancel()
        scope.cancel()
        if (ownsClient) client.close()
    }

    /**
     * One ranged GET at [target], streamed through a bounded pipe. Returns once the response has
     * begun, which [HttpReaderPolicy.connectTimeout] bounds: that is what limits a seek. A live
     * stream asks for no range, because its bytes have no place to resume from: the answer
     * continues from the live edge, and counts on from [target].
     */
    private suspend fun openAt(target: Long): ByteReadChannel {
        if (closed) throw KtorMediaIoException("openAt after close on $shown")
        val first = holdFirstBody(target) ?: return request(target, null)
        return try {
            request(target, first)
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            // A server that takes one connection at a time refuses the second. It gets the first one
            // back, and the question again. A busy one or a lost connection goes through the waits
            // of [read], as without a held response.
            val refused = failure is KtorMediaIoException && !failure.retryable
            if (!first.release() || !refused) throw failure
            val _ = related.takeRefusal()
            request(target, null)
        }
    }

    /**
     * Keeps the first response aside when the reads jump from it to the end of the file, where a film
     * can keep its index: they come back to it at once (#1846). Null when there is nothing to keep.
     */
    private fun holdFirstBody(target: Long): HeldResponse? {
        val channel = body?.takeIf { onFirstBody } ?: return null
        val known = size ?: return null
        // A stored segment, a radio stream, a file that still grows and a closed range each read on
        // by rules of their own.
        if (!seekable || live || growing || stored?.isFile == false || icy != null || rangeEnd != null) return null
        if (target <= bodyPosition || known - target > INDEX_REACH_BYTES) return null
        val aside = HeldResponse(channel, bodyJob, bodyPosition)
        held = aside
        body = null
        bodyJob = null
        onFirstBody = false
        scope.launch {
            delay(HOLD_FOR)
            aside.release()
        }
        return aside
    }

    /** The held first response as the current one, when it stands at [target] and is still there. */
    private fun resumeHeld(target: Long): ByteReadChannel? {
        val aside = held?.takeIf { it.position == target } ?: return null
        held = null
        val (channel, job) = aside.take() ?: return null
        dropBody()
        rangeEnd = null
        body = channel
        bodyJob = job
        bodyPosition = target
        return channel
    }

    /** The request of [openAt]. [beside] is the held response, let go when the server stays silent. */
    private suspend fun request(target: Long, beside: HeldResponse?): ByteReadChannel {
        // The store stopped answering part way through a downloaded file, and an offline player
        // asks nothing (#1458).
        related.downloads?.let { if (it.offline) throw it.missing(uri) }
        dropBody()
        val pipe = ByteChannel(autoFlush = true)
        val answered = CompletableDeferred<Unit>()
        bodyJob = scope.launch {
            val sent = TimeSource.Monotonic.markNow()
            val told = related.told(uri, target, meter)
            try {
                guarded(client, redirects) { mark ->
                    client.prepareGet(told?.uri ?: uri) {
                        told?.send(this)
                        mark()
                        askWhereItLands()
                        sendHeaders(requestHeaders, related)
                        askForTitles(requestHeaders)
                        if (!live) {
                            // A rewind to zero asks for a range too, so its answer is checked like any other.
                            askForPlainBytes(requestHeaders)
                            header(HttpHeaders.Range, "bytes=$target-")
                            // A server that honours this answers with the whole file, not a range, when
                            // the file changed since the first response.
                            (entityTag ?: lastModified?.takeIf { stored != null })?.takeUnless { growing }?.let { header(HttpHeaders.IfRange, it) }
                        }
                    }.execute { response ->
                        redirects?.refuseHidden(response, shown)
                        if (live) {
                            checkLiveAnswer(response)
                        } else {
                            checkRangedAnswer(response, target)
                        }
                        answeredInterval = icyInterval(response.headers[ICY_METAINT_HEADER])
                        val coding = contentCoding(response)
                        if (coding != null && size != null) {
                            throw KtorMediaIoException("the file at $shown changed since it was opened: it is now compressed with $coding")
                        }
                        val bytes = if (coding == null) response.bodyAsChannel() else decodedWhole(response, coding, target, shown)
                        answered.complete(Unit)
                        copyMeasured(bytes, pipe, meter, sent, endless = live)
                        pipe.close()
                    }
                }
            } catch (failure: Throwable) {
                answered.completeExceptionally(failure)
                pipe.close(failure)
            }
        }
        body = pipe
        bodyPosition = target
        val answeredInTime = try {
            withTimeoutOrNull(policy.connectTimeout) {
                // A server that serves one connection at a time may make the second one wait.
                if (beside != null && withTimeoutOrNull(HELD_ANSWER_WAIT) { answered.await() } == null) beside.release()
                answered.await()
            } != null
        } catch (failure: Throwable) {
            dropBody()
            throw failure
        }
        if (!answeredInTime) {
            dropBody()
            throw KtorMediaIoException(
                "no answer from $shown within ${policy.connectTimeout} for byte $target",
                retryable = true,
            )
        }
        // A new response counts its interval from its own first byte (#423).
        val interval = answeredInterval
        icy = when {
            interval == null -> null
            icy?.interval == interval -> icy?.also { it.restart() }
            else -> IcyTitles(interval)
        }
        return pipe
    }

    /** Refuses an answer to a ranged read at [target] that does not continue the same file there. */
    private fun checkRangedAnswer(response: HttpResponse, target: Long) {
        val ok = response.status == HttpStatusCode.PartialContent ||
            (target == 0L && response.status == HttpStatusCode.OK)
        if (!ok && rangesUnproven && response.status == HttpStatusCode.OK) {
            // It offered ranges at the open and serves none: no seek can land, and the file did
            // not change, so nothing stored is dropped (#870).
            throw KtorMediaIoException(
                "$shown offered byte ranges, but answered ${named(response.status)} to a ranged read at byte $target, so it cannot seek",
            )
        }
        if (response.status == HttpStatusCode.PartialContent) rangesUnproven = false
        // 416 at the end of a file that is still being written: nothing new yet (#1482).
        if (looking && response.status == HttpStatusCode.RequestedRangeNotSatisfiable) {
            throw KtorMediaIoException("the file at $shown ends at byte $target", retryable = false, atEnd = true)
        }
        if (!ok) {
            related.answered(uri, response.status)
            // The whole file in answer to a range is another file than the stored one.
            if (response.status == HttpStatusCode.OK) stored?.changed()
            val changed = if (entityTag != null && response.status == HttpStatusCode.OK) {
                ", so the file changed since it was opened"
            } else {
                ""
            }
            throw KtorMediaIoException(
                "server answered ${named(response.status)} to a ranged read at byte $target of $shown$changed",
                // A busy server may pass. A refusal, or no ranges at all, will not.
                retryable = mayPass(response.status),
                retryAfter = retryAfter(response),
                status = response.status,
            )
        }
        // The bytes must start where the reader stands, in the same file, or they would
        // splice in the wrong place (#283). RFC 9110, 14.4: Content-Range names the
        // range the body holds, so a 206 without a valid one proves nothing.
        val total = if (response.status == HttpStatusCode.PartialContent) {
            val range = answeredRange(response, target, until = null)
                ?: throw KtorMediaIoException(
                    "server answered a ranged read at byte $target of $shown with no valid Content-Range",
                )
            if (range.first != target) {
                throw KtorMediaIoException(
                    "server answered from byte ${range.first} to a ranged read at byte $target of $shown",
                )
            }
            // A server may send less than was asked for, and a read past that asks for the next part.
            val whole = if (hiddenParts) size else range.complete
            rangeEnd = (range.last + 1).takeIf { whole != null && it < whole }
            if (rangeEnd != null) whole else range.complete
        } else {
            rangeEnd = null
            statedLength(response)
        }
        val known = size
        // A larger total is the same file with more in it, and its tag and date moved along (#1482).
        if (growing && known != null && total != null && total >= known) {
            size = total
            return
        }
        if (known != null && total != known) {
            stored?.changed()
            throw KtorMediaIoException(
                "the file at $shown changed since it was opened: it had $known bytes and has ${total ?: "an unknown size"}",
            )
        }
        val tag = response.headers[HttpHeaders.ETag]
        if (entityTag != null && tag != null && tag != entityTag) {
            stored?.changed()
            throw KtorMediaIoException(
                "the file at $shown changed since it was opened: its entity tag was $entityTag and is $tag",
            )
        }
        // A stored resource with no entity tag is the same file only while its date of change is.
        val modified = response.headers[HttpHeaders.LastModified]
        if (stored != null && entityTag == null && lastModified != null && modified != null && modified != lastModified) {
            stored?.changed()
            throw KtorMediaIoException("the file at $shown changed since it was stored: it was last modified $modified")
        }
    }

    /**
     * Refuses a live stream's answer to a reconnect that cannot continue it: anything but 200, and
     * a body of another type than the stream's, such as a page of markup that would reach the
     * decoder as sound. A 404 or 410 says the station is gone, for now or for good.
     */
    private fun checkLiveAnswer(response: HttpResponse) {
        val status = response.status
        if (status == HttpStatusCode.NotFound || status == HttpStatusCode.Gone) {
            throw KtorMediaIoException(
                "the live stream $shown is gone: the reconnect was answered ${named(status)}",
                retryable = true,
                streamEnded = true,
                status = status,
            )
        }
        if (status != HttpStatusCode.OK) {
            related.answered(uri, status)
            throw KtorMediaIoException(
                "server answered ${named(status)} to a reconnect to the live stream $shown",
                retryable = mayPass(status),
                retryAfter = retryAfter(response),
                status = status,
            )
        }
        val was = contentType?.substringBefore(';')?.trim()?.lowercase()
        val now = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()?.lowercase()
        if (was != null && now != null && was != now) {
            throw KtorMediaIoException("the live stream $shown was $was and its reconnect answered $now")
        }
    }

    /** Gives up the current response. The next read opens a new one at [position]. */
    private fun dropBody() {
        body?.cancel()
        bodyJob?.cancel()
        body = null
        bodyJob = null
        onFirstBody = false
    }

    /** Opens readers. */
    public companion object {
        /** What a playlist, a manifest and a list start with, the mark of UTF-8 among them. */
        internal const val TEXT_STARTS = "#<{[\u00EF"

        /** How near the end of a file a jump must land to be taken for a look at its index. */
        private const val INDEX_REACH_BYTES = 16L * 1024 * 1024

        /** How long the first response is held while the reads are elsewhere. */
        private val HOLD_FOR = 10.seconds

        /** How long a request beside the held response may go unanswered before that response is let go. */
        private val HELD_ANSWER_WAIT = 1.seconds

        /** How often a growing file's server is asked for more. */
        private val LOOK_EVERY = 1.seconds

        /**
         * Probes [uri] and returns a reader positioned at byte zero. The probe's own response
         * body becomes the first stream, so a plain open costs exactly one request. While the
         * server answers that it is busy, the open tries again, see [HttpReaderPolicy.retryOpenFor].
         *
         * A null [client] creates a private one on the platform engine (OkHttp on Android and the JVM,
         * Darwin on Apple, fetch on the web), named rather than found on the classpath, and
         * closes it with the reader; a shared client stays the caller's to close. [policy] limits
         * every wait, this probe's included.
         */
        @Throws(Exception::class)
        public suspend fun open(
            uri: String,
            client: HttpClient? = null,
            headers: Map<String, String> = emptyMap(),
            policy: HttpReaderPolicy = HttpReaderPolicy(),
        ): KtorMediaIo = whileServerIsBusy(policy, uri) { open(uri, client, headers, policy, redirects = null) }

        /**
         * [open], with every redirect of every request this reader makes checked by [redirects]. A
         * [meter] shared by several readers measures the network rate of all of them together.
         */
        internal suspend fun open(
            uri: String,
            client: HttpClient?,
            headers: Map<String, String>,
            policy: HttpReaderPolicy,
            redirects: RedirectRule?,
            defaultHeaders: Map<String, String> = emptyMap(),
            meter: DownloadMeter = DownloadMeter(),
            /** The segment store of this open (#547), or null to keep nothing. */
            reuse: SegmentReuse? = null,
            /** The proxy that a client made here sends every request through (#703), or null. */
            proxy: NetworkProxy? = null,
            /** What was downloaded for offline playback, which answers before the network (#680), or null. */
            downloads: Downloads? = null,
            /** Whether the server may still be writing the resource, see [copyMeasured] (#1406). */
            arriving: Boolean = false,
            /** The only bytes that will be read, which the first request then asks for (#1712), or null for all. */
            wanted: LongRange? = null,
            /** What the item says of being live (#1893), or null to go by the answer. */
            isLive: Boolean? = null,
            /** Whether the reader closes the client at its end, as it does with one that it made. */
            ownsClient: Boolean = client == null,
        ): KtorMediaIo {
            // A user name and password in the address become its login, sent to the item's own
            // origin as the item's headers are, and the address is requested without them (#448).
            val login = basicLogin(uri)
            val requested = login?.uri ?: uri
            val itemHeaders = login?.let { withLogin(headers, it) } ?: headers
            val related = RelatedRequests(requested, defaultHeaders, itemHeaders, downloads, isLive, currentCmcdSession()?.let(::CmcdRequests))
            val http = client ?: itemClient(proxy)
            keepHeadersOnServer(http)
            // The item itself, when it is one plain file, meets the store too (#1580).
            val early = ArrayList<PlaybackWarning>()
            val keeps = reuse?.takeIf { it.store.maxFileBytes > 0 && wanted == null && isLive != true && !arriving && downloads?.mayAnswer(requested) != true }
            val plan = keeps?.plan(requested, itemHeaders, isFile = true) { early += it }
            val reader = try {
                val fresh = plan?.fresh()?.takeIf { record ->
                    redirects == null || requested == record.location || runCatching { redirects.check(Url(requested), Url(record.location)) }.isSuccess
                }
                val spans = if (fresh != null) plan.spans() else null
                if (fresh != null && spans != null) {
                    storedReader(http, ownsClient, requested, itemHeaders, related, policy, redirects, meter, reuse, fresh, spans)
                } else {
                    open(
                        requested, http, ownsClient, itemHeaders, related, policy, redirects, meter, reuse, plan,
                        from = wanted?.first ?: 0L, until = wanted?.last, arriving = arriving,
                    )
                }
            } catch (failure: Throwable) {
                plan?.abandon()
                throw failure
            }
            reader.earlyWarnings = early.toList()
            return reader
        }

        /** A reader made from the stored [record] alone. It sends a request only for bytes the store lacks. */
        private fun storedReader(
            client: HttpClient,
            ownsClient: Boolean,
            uri: String,
            headers: Map<String, String>,
            related: RelatedRequests,
            policy: HttpReaderPolicy,
            rule: RedirectRule?,
            meter: DownloadMeter,
            reuse: SegmentReuse?,
            record: StoredResponse,
            spans: StoredSpans,
        ): KtorMediaIo = KtorMediaIo(
            client = client,
            ownsClient = ownsClient,
            uri = uri,
            requestHeaders = headers,
            related = related,
            size = record.size,
            seekable = record.ranged || spans.isFile,
            location = record.location,
            contentType = record.contentType,
            entityTag = record.entityTag,
            date = record.date,
            live = false,
            firstBody = null,
            firstJob = null,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            policy = policy,
            redirects = rule,
            meter = meter,
            icyInterval = null,
            stationTags = emptyMap(),
            reuse = reuse,
            stored = spans,
            lastModified = record.lastModified,
        )

        /**
         * A reader of [uri] at [offset] whose first request asks for that range, [length] bytes
         * of it when known (#619), on a [client] the caller keeps. A server that ignores the range
         * answers from byte 0, and the reader then seeks.
         */
        internal suspend fun openAt(
            uri: String,
            client: HttpClient,
            policy: HttpReaderPolicy,
            redirects: RedirectRule?,
            meter: DownloadMeter,
            offset: Long,
            length: Long?,
        ): KtorMediaIo {
            val login = basicLogin(uri)
            val requested = login?.uri ?: uri
            val headers = login?.let { withLogin(emptyMap(), it) } ?: emptyMap()
            val related = RelatedRequests(requested, emptyMap(), headers)
            val until = length?.takeIf { it > 0 }?.let { offset + it - 1 }
            return open(requested, client, ownsClient = false, headers, related, policy, redirects, meter, from = offset, until = until)
                .positionedAt(offset)
        }

        /** Probes [uri] on [http], which the new reader closes when it [ownsClient]. */
        private suspend fun open(
            uri: String,
            http: HttpClient,
            ownsClient: Boolean,
            headers: Map<String, String>,
            related: RelatedRequests,
            policy: HttpReaderPolicy,
            redirects: RedirectRule?,
            meter: DownloadMeter,
            reuse: SegmentReuse? = null,
            /** The stored entry of [uri], when it is a segment the store keeps. */
            plan: StorePlan? = null,
            /** The first byte the probe asks for (#619). */
            from: Long = 0L,
            /** The last byte the probe asks for, inclusive, or null for the end. */
            until: Long? = null,
            /** Whether the server may still be writing the resource (#1406). */
            arriving: Boolean = false,
        ): KtorMediaIo {
            // An address that the media names can carry a login of its own, as the item's can.
            basicLogin(uri)?.let { login ->
                return open(login.uri, http, ownsClient, withLogin(headers, login), related, policy, redirects, meter, reuse, plan, from, until, arriving)
            }
            // A downloaded resource answers with no request, and an offline player asks nothing (#680).
            related.downloads?.let { downloads ->
                val found = downloads.find(uri)
                if (found != null) {
                    val (record, spans) = found
                    return KtorMediaIo(
                        client = http,
                        ownsClient = ownsClient,
                        uri = uri,
                        requestHeaders = headers,
                        related = related,
                        size = record.size,
                        seekable = true,
                        location = record.location,
                        contentType = record.contentType,
                        entityTag = null,
                        date = record.date,
                        live = false,
                        firstBody = null,
                        firstJob = null,
                        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                        policy = policy,
                        redirects = redirects,
                        meter = meter,
                        icyInterval = null,
                        stationTags = emptyMap(),
                        reuse = reuse,
                        stored = spans,
                    ).positionedAt(from)
                }
                if (downloads.offline) {
                    if (ownsClient) http.close()
                    throw downloads.missing(uri)
                }
            }
            val shown = shownUri(uri)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val probe = CompletableDeferred<Probe>()
            // An answer carries the store entry it now holds. An open that already gave up, by a
            // cancel or its timeout, never takes it, so the entry goes back here, or the store
            // could never evict it (#851).
            fun handOver(answer: Probe) {
                if (!probe.complete(answer)) answer.stored?.close()
            }
            val pipe = ByteChannel(autoFlush = true)
            val job = scope.launch {
                val sent = TimeSource.Monotonic.markNow()
                val requestSeconds = reuse?.nowSeconds?.invoke() ?: 0L
                val told = related.told(uri, from, meter)
                try {
                    guarded(http, redirects) { mark ->
                        http.prepareGet(told?.uri ?: uri) {
                            told?.send(this)
                            mark()
                            askWhereItLands()
                            sendHeaders(headers, related)
                            askForTitles(headers)
                            askForPlainBytes(headers)
                            header(HttpHeaders.Range, if (from == 0L && until == null) "bytes=0-" else "bytes=$from-${until ?: ""}")
                            // A stale stored segment asks whether it changed, and a 304 keeps its bytes (#547).
                            plan?.condition()?.let { (name, value) -> header(name, value) }
                        }.execute { response ->
                            redirects?.refuseHidden(response, shown)
                            noteAnswer(uri)
                            if (plan != null && response.status == HttpStatusCode.NotModified) {
                                plan.revalidated(factsOf(response), requestSeconds)?.let { record ->
                                    handOver(
                                        Probe(
                                            record.size, record.ranged || plan.isFile, record.entityTag, record.location, record.contentType,
                                            record.date, lastModified = record.lastModified, stored = plan.spans(), hasBody = false,
                                        ),
                                    )
                                    pipe.close()
                                    return@execute
                                }
                            }
                            // A weak tag cannot make a range request conditional, so only a strong one is kept.
                            val tag = response.headers[HttpHeaders.ETag]?.takeUnless { it.startsWith("W/") }
                            // The request that answered, after every redirect Ktor or the browser followed.
                            val location = (if (http.engine is ReaderEngine) response.headers[LANDED_HEADER] ?: uri else landedAt(response)).let { related.cmcd?.plain(it) ?: it }
                            val type = response.headers[HttpHeaders.ContentType]
                            val date = response.headers[HttpHeaders.Date]
                            // Shoutcast and Icecast name the station in headers of their own (#508).
                            val said = related.saysLive(uri)
                            val radio = said != false && response.headers.names().any {
                                it.startsWith("icy-", ignoreCase = true) || it.startsWith("ice-", ignoreCase = true)
                            }
                            // A station that puts title blocks in its bytes cannot be read from a byte of
                            // its choosing, so it is not seekable whatever it answered (#423).
                            val interval = icyInterval(response.headers[ICY_METAINT_HEADER])
                            val station = stationTagsOf(response.headers)
                            val coding = contentCoding(response)
                            if (coding != null && (response.status == HttpStatusCode.OK || response.status == HttpStatusCode.PartialContent)) {
                                // Asked for plain bytes, and answered with the only copy the server
                                // has. Its size and its ranges count the coded bytes, so the reader
                                // takes neither from it, and reads it from its start (#1104).
                                suspend fun readWhole(answer: HttpResponse, coding: BodyCoding?) {
                                    val plain = decodedWhole(answer, coding, from, shown)
                                    plan?.let { storeAnswer(it, answer, headers, location, null, ranged = false, type, plain = false, requestSeconds) }
                                    handOver(Probe(null, seekable = false, null, location, type, date, stationTags = station))
                                    copyMeasured(plain, pipe, meter, sent)
                                    pipe.close()
                                }
                                if (!decodedRangeIsCut || response.status == HttpStatusCode.OK || from != 0L) {
                                    readWhole(response, coding)
                                    return@execute
                                }
                                // This client ends the decoded range early, so the file is asked for whole.
                                http.prepareGet(told?.uri ?: uri) {
                                    told?.send(this)
                                    mark()
                                    askWhereItLands()
                                    sendHeaders(headers, related)
                                    askForPlainBytes(headers)
                                }.execute { whole ->
                                    redirects?.refuseHidden(whole, shown)
                                    if (whole.status != HttpStatusCode.OK) {
                                        throw refusedOpen(shown, whole)
                                    }
                                    readWhole(whole, contentCoding(whole))
                                }
                                return@execute
                            }
                            when (response.status) {
                                HttpStatusCode.PartialContent -> {
                                    // Content-Range: bytes from-last/total, total possibly "*". A range that
                                    // does not start where it was asked would be read at the wrong byte (#283).
                                    val range = answeredRange(response, from, until)
                                    if (range == null || range.first != from) {
                                        throw KtorMediaIoException(
                                            "cannot open $shown: it answered the read from byte $from with the range " +
                                                "${response.headers[HttpHeaders.ContentRange]}",
                                        )
                                    }
                                    // The length of a part says nothing of the file, so the file is asked for its
                                    // own when the answer can be one (#1782).
                                    val hidden = headersMayBeHidden && response.headers[HttpHeaders.ContentRange] == null
                                    val answered = range.last - range.first + 1
                                    val whole = range.complete?.takeIf { hidden && ((related.isItem(uri) && isWorthSeeking(type)) || isRound(answered)) }
                                        ?.let { claimed -> lengthOf(http, uri, headers, related, range = null, mark)?.takeIf { it > claimed } }
                                    val complete = whole ?: range.complete
                                    val isPart = complete != null && range.last + 1 < complete
                                    val kept = plan?.let {
                                        storeAnswer(it, response, headers, location, complete, ranged = true, type, interval == null && !radio, requestSeconds)
                                    }
                                    handOver(
                                        Probe(
                                            complete, seekable = interval == null && !(said == true && complete == null), tag, location, type, date,
                                            live = said == true && complete == null, interval, station,
                                            lastModified = response.headers[HttpHeaders.LastModified], stored = kept,
                                            startsAt = from, endsAt = if (until != null || isPart) range.last + 1 else null, hiddenParts = whole != null,
                                        ),
                                    )
                                }
                                HttpStatusCode.OK -> {
                                    // A browser may hide that the length counts compressed bytes, so there it
                                    // is only the size to prove below.
                                    var total = if (headersMayBeHidden) null else statedLength(response)
                                    val kept = plan?.let {
                                        storeAnswer(it, response, headers, location, total, ranged = false, type, interval == null && !radio, requestSeconds)
                                    }
                                    // Some servers answer a range over the whole file with 200 and still
                                    // serve every later range, which they say with Accept-Ranges, as
                                    // FFmpeg's own http reader reads it (#870). The first real range
                                    // proves it, in checkRangedAnswer.
                                    val offersRanges = response.headers.getAll(HttpHeaders.AcceptRanges).orEmpty()
                                        .flatMap { it.split(',') }.any { it.trim().equals("bytes", ignoreCase = true) }
                                    // A browser hides that header of another server too, so the last byte is
                                    // asked for instead, which proves the ranges and the size (#1782). Only the
                                    // item itself is worth the request, and a playlist is read whole anyway.
                                    val toProve = statedLength(response).takeIf {
                                        headersMayBeHidden && from == 0L && until == null && related.isItem(uri) && isWorthSeeking(type) &&
                                            (offersRanges || response.headers[HttpHeaders.AcceptRanges] == null)
                                    }
                                    if (toProve != null && toProve > 1 && lengthOf(http, uri, headers, related, "bytes=${toProve - 1}-", mark) == 1L) total = toProve
                                    val seekable = (offersRanges || headersMayBeHidden) && total != null && interval == null && !radio
                                    handOver(
                                        Probe(
                                            total, seekable = seekable, tag, location, type, date, live = total == null && (radio || said == true), interval, station,
                                            lastModified = response.headers[HttpHeaders.LastModified], stored = kept,
                                            rangesUnproven = seekable && !headersMayBeHidden,
                                            isWholeFile = !seekable && !radio && said != true && interval == null && from == 0L && until == null && related.isItem(uri),
                                        ),
                                    )
                                }
                                else -> {
                                    // An address the item's reader opens after the item did (#453).
                                    related.answered(uri, response.status)
                                    // An answer that is final leaves nothing stored for the address.
                                    if (!mayPass(response.status)) plan?.refused()
                                    throw refusedOpen(shown, response)
                                }
                            }
                            copyMeasured(
                                response.bodyAsChannel(), pipe, meter, sent, arriving = arriving,
                                endless = related.isItem(uri) && response.headers[HttpHeaders.ContentLength] == null,
                            )
                            pipe.close()
                        }
                    }
                } catch (failure: Throwable) {
                    pipe.close(failure)
                    probe.completeExceptionally(failure)
                }
            }
            val answer = try {
                withTimeoutOrNull(policy.connectTimeout) { probe.await() }
                    ?: throw KtorMediaIoException("no answer from $shown within ${policy.connectTimeout}", retryable = true)
            } catch (failure: Throwable) {
                // A probe that completed while the wait was ending holds the store entry its answer
                // took; it is closed here, or nothing ever would (#851).
                if (!probe.completeExceptionally(failure)) {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    runCatching { probe.getCompleted() }.getOrNull()?.stored?.close()
                }
                scope.cancel()
                if (ownsClient) http.close()
                throw failure.inOwnWords(shown, redirects)
            }
            return KtorMediaIo(
                client = http,
                ownsClient = ownsClient,
                uri = uri,
                requestHeaders = headers,
                related = related,
                size = answer.size,
                seekable = answer.seekable,
                location = answer.location,
                contentType = answer.contentType,
                entityTag = answer.entityTag,
                date = answer.date,
                live = answer.live,
                firstBody = pipe.takeIf { answer.hasBody },
                firstJob = job,
                scope = scope,
                policy = policy,
                redirects = redirects,
                meter = meter,
                icyInterval = answer.icyInterval,
                stationTags = answer.stationTags,
                reuse = reuse,
                stored = answer.stored,
                lastModified = answer.lastModified,
                startsAt = answer.startsAt,
                firstBodyEnd = answer.endsAt,
                rangesUnproven = answer.rangesUnproven,
                hiddenParts = answer.hiddenParts,
                isForwardOnlyFile = answer.isWholeFile,
            )
        }
    }
}

/** Sets [headers] on the request. Those that [related] calls the item's own stay on the server it asks. */
private fun io.ktor.client.request.HttpRequestBuilder.sendHeaders(headers: Map<String, String>, related: RelatedRequests) {
    headers.forEach { (key, value) -> header(key, value) }
    stayOnServer(related.itemNames(headers))
    mayAnswerDigest()
}

/**
 * Asks a Shoutcast or Icecast station for its song titles (#423), unless the item's own headers
 * already say whether to, as FFmpeg's `http` asks by default. A server that is no station ignores it.
 */
private fun io.ktor.client.request.HttpRequestBuilder.askForTitles(headers: Map<String, String>) {
    if (headers.keys.none { it.equals(ICY_METADATA_HEADER, ignoreCase = true) }) header(ICY_METADATA_HEADER, "1")
}

/**
 * Asks for the bytes as the file has them, unless the item's own headers name a coding (#1104). With
 * a compressed copy, a range and a size count bytes that no reader sees. A browser sets this header
 * itself and ignores this one.
 */
private fun io.ktor.client.request.HttpRequestBuilder.askForPlainBytes(headers: Map<String, String>) {
    attributes.put(READS_CODINGS, Unit)
    if (headers.keys.none { it.equals(HttpHeaders.AcceptEncoding, ignoreCase = true) }) header(HttpHeaders.AcceptEncoding, PLAIN_BYTES)
}

private const val PLAIN_BYTES = "identity"

/** How the body of an answer is compressed, such as `gzip`. [unpacked] when the client below has undone it already. */
internal class BodyCoding(val name: String, val unpacked: Boolean) {
    override fun toString(): String = name
}

/** The compression of [response]'s body, such as `gzip`, or null for plain bytes. */
private fun contentCoding(response: HttpResponse): BodyCoding? = contentCoding(response.headers, response.call.attributes)

/**
 * The compression that [headers] name. Where the system or a plugin of the app's client decodes the body itself, Ktor
 * takes the coding and the length out of the headers and lists the coding in [attributes], while the range still
 * counts the packed bytes (#1916).
 */
internal fun contentCoding(headers: io.ktor.http.Headers, attributes: Attributes): BodyCoding? {
    val named = headers[HttpHeaders.ContentEncoding]
    val taken = if (named != null || headers[HttpHeaders.ContentLength] != null) null else takenCodings(attributes)?.let { attributes.getOrNull(it) as? List<*> }?.lastOrNull() as? String
    val name = (named ?: taken)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != PLAIN_BYTES } ?: return null
    return BodyCoding(name, unpacked = named == null)
}

/** The key of the list in [attributes] of the codings that Ktor took out of the headers, or null when it took none. */
private fun takenCodings(attributes: Attributes): AttributeKey<Any>? {
    @Suppress("UNCHECKED_CAST")
    return attributes.allKeys.firstOrNull { it.name == TAKEN_CODINGS } as AttributeKey<Any>?
}

/** Takes out of [attributes] what an answer before a redirect was packed with. Ktor hands the list on to the next request. */
internal fun forgetTakenCodings(attributes: Attributes) {
    takenCodings(attributes)?.let { attributes.remove(it) }
}

/** The name Ktor gives its list of the codings it took out of the headers. */
private const val TAKEN_CODINGS = "DecompressionListAttribute"

/** The decoded body of [response], which [coding] compressed as a whole, so only its start can be read. */
private suspend fun decodedWhole(response: HttpResponse, coding: BodyCoding?, from: Long, shown: String): ByteReadChannel {
    if (from != 0L && coding != null) {
        throw KtorMediaIoException("the server sends $shown only compressed with $coding, which cannot be read from byte $from")
    }
    if (coding == null || coding.unpacked) return response.bodyAsChannel()
    return decodedBody(coding.name, response.bodyAsChannel())
        ?: throw KtorMediaIoException("the server sends $shown only compressed with $coding, which this player does not read")
}

/** The block interval an `icy-metaint` header names, or null for none or one that is not a positive count. */
private fun icyInterval(value: String?): Int? = value?.trim()?.toIntOrNull()?.takeIf { it > 0 }

/**
 * A station's own description from its headers (#423): its name, genre, description and web
 * address, under the names FFmpeg's `http` gives them, `icy-name` and the rest.
 */
private fun stationTagsOf(headers: io.ktor.http.Headers): Map<String, String> = buildMap {
    for (name in STATION_HEADERS) {
        headers[name]?.trim()?.takeIf { it.isNotEmpty() }?.let { put(name, it) }
    }
}

private val STATION_HEADERS = listOf("icy-name", "icy-genre", "icy-description", "icy-url")

/**
 * The client a reader makes for itself when it is given none, as the automatic transport does for
 * each item: the item's reader and every reader it opens for the addresses the media names share
 * it, and it closes with the item (#449).
 *
 * It keeps cookies, because some CDNs protect a stream with one: the playlist's or the manifest's
 * response sets a session cookie, and every segment must send it back, which FFmpeg's own HLS
 * reader does. A cookie goes back only to the hosts and paths its own rules name, and the store dies
 * with the client, so one item's session never reaches another item or another player. A cookie
 * the item sets in its headers is kept with the others. With a [proxy], every request goes through
 * it (#703).
 */
internal fun itemClient(proxy: NetworkProxy? = null): HttpClient = playerHttpClient(proxy) {
    install(HttpCookies) { storage = AcceptAllCookiesStorage() }
}

/** An address's user name and password as a Basic login, and the address without them. */
internal class BasicLogin(val uri: String, val authorization: String)

/**
 * The login in [uri], an http or https address written `scheme://user:password@host/...`, or null
 * when it has none (#448).
 *
 * FFmpeg's own http reader logs in with such an address, and so do ffplay, VLC and mpv, which is
 * how private Icecast servers, NAS media servers and cameras are commonly given. Ktor sends the
 * login only through its own basic auth call, and OkHttp keeps it in the address unsent, so the
 * reader lifts it out into a Basic `Authorization` header here. The header is one of the item's
 * own, so it goes only to the item's scheme, host and port, and Ktor drops it on a redirect to
 * another host. The user name and the password are read percent-decoded, as the address spells
 * them, and sent as UTF-8.
 */
internal fun basicLogin(uri: String): BasicLogin? {
    val url = runCatching { Url(uri) }.getOrNull() ?: return null
    if (url.protocol != URLProtocol.HTTP && url.protocol != URLProtocol.HTTPS) return null
    val user = url.user ?: return null
    if (user.isEmpty() && url.password.isNullOrEmpty()) return null
    val bare = URLBuilder(url).apply {
        this.user = null
        this.password = null
    }.buildString()
    val token = "$user:${url.password.orEmpty()}".encodeToByteArray().encodeBase64()
    return BasicLogin(bare, "Basic $token")
}

/** [headers] with [login] added, unless they carry an `Authorization` of their own, which wins. */
internal fun withLogin(headers: Map<String, String>, login: BasicLogin): Map<String, String> =
    if (headers.keys.any { it.equals(HttpHeaders.Authorization, ignoreCase = true) }) {
        headers
    } else {
        headers + (HttpHeaders.Authorization to login.authorization)
    }

/** What the first response said about the file. */
private class Probe(
    val size: Long?,
    val seekable: Boolean,
    val entityTag: String?,
    val location: String,
    val contentType: String?,
    val date: String?,
    val live: Boolean = false,
    /** How many audio bytes come between two title blocks, or null for none (#423). */
    val icyInterval: Int? = null,
    /** The station's own headers (#423). */
    val stationTags: Map<String, String> = emptyMap(),
    val lastModified: String? = null,
    /** The reader's entry in the segment store (#547), or null when the answer is not stored. */
    val stored: StoredSpans? = null,
    /** False for a 304, whose bytes are the stored ones. */
    val hasBody: Boolean = true,
    /** The byte the response starts at (#619). */
    val startsAt: Long = 0L,
    /** True when a 200 offered byte ranges and no 206 has shown them yet (#870). */
    val rangesUnproven: Boolean = false,
    /** Where a response to a closed range, or one that is a part of what was asked for, ends, exclusive, or null. */
    val endsAt: Long? = null,
    val hiddenParts: Boolean = false,
    /** True for the whole file from a server that offers no part of it (#1800). */
    val isWholeFile: Boolean = false,
)

/** The headers of [response] that decide whether and how long the segment store keeps it. */
private fun factsOf(response: HttpResponse): ResponseFacts = ResponseFacts(
    cacheControl = response.headers.getAll(HttpHeaders.CacheControl).orEmpty(),
    vary = response.headers.getAll(HttpHeaders.Vary).orEmpty(),
    entityTag = response.headers[HttpHeaders.ETag],
    lastModified = response.headers[HttpHeaders.LastModified],
    date = response.headers[HttpHeaders.Date],
    expires = response.headers[HttpHeaders.Expires],
    age = response.headers[HttpHeaders.Age],
)

/**
 * Tells [plan] what the server answered for a segment, and returns the reader's entry when the
 * answer is stored. [explicit] are the headers the reader set. The request as it was sent may
 * carry more, such as a cookie the client keeps, and an answer that varies by one of those is not
 * stored, because the next request cannot be matched to it. [plain] is false for an answer with
 * title blocks in its bytes.
 */
private fun storeAnswer(
    plan: StorePlan,
    response: HttpResponse,
    explicit: Map<String, String>,
    location: String,
    size: Long?,
    ranged: Boolean,
    contentType: String?,
    plain: Boolean,
    requestSeconds: Long,
): StoredSpans? {
    val facts = factsOf(response)
    val vary = varyNames(facts.vary)
    val sent = response.call.request.headers
    val sentCredentials = SegmentReuse.CREDENTIAL_HEADERS.any { sent[it] != null }
    // Any varied header the request carried with another value than the reader's own headers give,
    // such as one the application's client adds through defaultRequest, means the next request
    // cannot be matched to this answer, so it is not stored. Only the credential headers were
    // compared, and an answer was stored under a value nobody sent (#850).
    // The reader itself asks every server for plain bytes, so that header never differs (#1104).
    val sentVaried = vary.orEmpty().any {
        sent[it] != SegmentReuse.headerValue(explicit, it) &&
            !(it.equals(HttpHeaders.AcceptEncoding, ignoreCase = true) && sent[it] == PLAIN_BYTES)
    }
    val fresh = if (size == null || !plain) {
        null
    } else {
        StoredResponse.of(facts, location, size, ranged, contentType, requestSeconds, plan.nowSeconds())
    }
    plan.answered(fresh, vary, sentCredentials, sentVaried)
    return plan.spans()
}

/**
 * The headers of the requests that a reader's related readers send. [defaults] go to every address.
 * [itemHeaders] go only to the scheme, host and port of [itemUri], because the addresses come from
 * the media and a header there may be a credential.
 */
internal class RelatedRequests(
    itemUri: String,
    private val defaults: Map<String, String>,
    private val itemHeaders: Map<String, String>,
    /** What was downloaded for offline playback (#680), which every reader of the item asks first, or null. */
    val downloads: Downloads? = null,
    /** See [io.github.yuroyami.kiteplayer.MediaItem.isLive]. */
    private val isLive: Boolean? = null,
    /** What the requests tell the delivery network of playback, or null for nothing (#1578). */
    val cmcd: CmcdRequests? = null,
) {
    private val item = itemUri
    private val itemOrigin = originOrNull(itemUri)

    /** What a request of [uri] from byte [from] tells the delivery network, or null when it tells nothing (#1578). */
    fun told(uri: String, from: Long, meter: DownloadMeter?): CmcdData? = cmcd?.data(uri, from, isItem(uri), meter?.bitsPerSecond())

    /** Whether [uri] is the item's own address, and not one that its playlist or manifest names. */
    fun isItem(uri: String): Boolean = uri == item

    /** What the item says of [uri] being live, or null when it says nothing or this is another address. */
    fun saysLive(uri: String): Boolean? = isLive.takeIf { isItem(uri) }

    /**
     * The newest 401 or 403 that a reader of this item had answered after the item opened (#453),
     * until [takeRefusal] hands it over. Shared by the item's reader and every one it opened, so
     * a segment refused on a CDN reaches the engine through the reader it holds.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private val refusal = AtomicReference<SourceRefusal?>(null)

    /** Notes that [uri] was answered [status], when that is a refusal a fresh address may cure. */
    @OptIn(ExperimentalAtomicApi::class)
    fun answered(uri: String, status: HttpStatusCode) {
        if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) refusal.store(SourceRefusal(uri, status.value))
    }

    @OptIn(ExperimentalAtomicApi::class)
    fun takeRefusal(): SourceRefusal? = refusal.exchange(null)

    fun headersFor(uri: String): Map<String, String> =
        if (itemOrigin != null && originOrNull(uri) == itemOrigin) itemHeaders else defaults

    /** The names in [headers] that a redirect to another server leaves behind: all but the [defaults]. */
    fun itemNames(headers: Map<String, String>): Set<String> =
        headers.filter { (name, value) -> defaults[name] != value }.keys

}

/** A typed failure from the http reader, surfaced to FFmpeg as an I/O error on the read. */
public class KtorMediaIoException internal constructor(
    message: String,
    /** True when a reconnect may cure it: a timeout, a response that ended early, a server error. */
    internal val retryable: Boolean,
    /** True when a live stream's reconnect was answered 404 or 410: the station may have ended (#508). */
    internal val streamEnded: Boolean = false,
    /** How long the server asks to be left alone before the next request, from `Retry-After`, or null (#1170). */
    internal val retryAfter: Duration? = null,
    /** True when the file has no byte where a read asked for one, which ends nothing in a growing file (#1482). */
    internal val atEnd: Boolean = false,
    gone: Boolean = false,
    /** True when an open was answered with a status that says to ask again later (#1801). */
    internal val busy: Boolean = false,
    /** What the server answered, when that is the failure. */
    internal val status: HttpStatusCode? = null,
    cause: Throwable? = if (gone) ResourceGone() else null,
    override val reason: SourceFailureReason = when {
        status != null -> SourceFailureReason.ofHttpStatus(status.value)
        gone || streamEnded -> SourceFailureReason.NotFound
        retryable -> SourceFailureReason.NoAnswer
        else -> SourceFailureReason.Other
    },
) : Exception(message, cause), SourceFailure {
    /** A failure that a reconnect cannot cure. */
    public constructor(message: String) : this(message, retryable = false)

    override val httpStatus: Int? get() = status?.value

    override val retryAfterMillis: Long? get() = retryAfter?.inWholeMilliseconds
}

/** The failure of an open of [shown] that the server answered with [response], in place of the file. */
private fun refusedOpen(shown: String, response: HttpResponse): KtorMediaIoException {
    val passes = mayPass(response.status)
    return KtorMediaIoException(
        "cannot open $shown: ${named(response.status)}", passes, retryAfter = retryAfter(response),
        gone = isGone(response.status), busy = passes, status = response.status,
    )
}

/**
 * Whether the reason for [status] may pass, so that the same request is worth making again: a server
 * error, an overloaded server or a request that took too long. A server that does not implement the
 * request or its HTTP version never will. An open, a ranged read and a live stream's reconnect all go
 * by this one rule (#1170).
 */
internal fun mayPass(status: HttpStatusCode): Boolean =
    (status.value >= 500 && status != HttpStatusCode.NotImplemented && status != HttpStatusCode.VersionNotSupported) || status == HttpStatusCode.RequestTimeout || status == HttpStatusCode.TooManyRequests

/** Whether [status] says that the server does not have the file, and not that it may have it later (#1827). */
internal fun isGone(status: HttpStatusCode): Boolean = status == HttpStatusCode.NotFound || status == HttpStatusCode.Gone

/** The wait that [response]'s `Retry-After` asks for, or null. */
internal fun retryAfter(response: HttpResponse): Duration? =
    parseRetryAfter(response.headers[HttpHeaders.RetryAfter], response.headers[HttpHeaders.Date])

/**
 * The wait that a `Retry-After` [value] asks for, a number of seconds or a date (RFC 9110, 10.2.3),
 * or null. A date counts from [serverDate], the answer's own `Date`, because the device's clock may be wrong.
 */
internal fun parseRetryAfter(value: String?, serverDate: String?): Duration? {
    val asked = value?.trim() ?: return null
    asked.toLongOrNull()?.let { return it.coerceAtLeast(0).seconds }
    val until = runCatching { asked.fromHttpToGmtDate() }.getOrNull() ?: return null
    val now = serverDate?.let { runCatching { it.fromHttpToGmtDate().timestamp }.getOrNull() } ?: (wallClockSeconds() * 1000)
    return (until.timestamp - now).coerceAtLeast(0).milliseconds
}

/**
 * Explicit HTTP/HTTPS resolver for a shared [HttpClient], default request headers or an
 * [HttpReaderPolicy] of its own; the automatic provider uses the default policy. Install
 * it as [io.github.yuroyami.kiteplayer.NetworkConfig.ioResolver]; other URIs pass to the backend.
 * Adding this module already supplies automatic transport for standard opens, whose private
 * clients close with each reader. Use this resolver when the application owns a shared client
 * or wants resolver-wide defaults. Per-item headers override these defaults.
 *
 * The defaults also go to every related address a reader opens, such as an HLS segment on another
 * server, and they follow a redirect. Per-item headers go only to the scheme, host and port of the
 * item's own address, so a redirect to another server drops them. Ktor still drops an `Authorization`
 * default on a redirect to another host.
 *
 * An address that answers with a DASH manifest plays as a DASH presentation, as the automatic
 * provider plays it: the manifest is recognised by its content type, by a path that ends in `.mpd`,
 * or by its root element when the type leaves room for one, and its segments open on this
 * resolver's client.
 *
 * The client this resolver creates is shared by every item it opens, so it keeps no cookies: one
 * item's session must not reach another. A stream protected by a cookie plays through the automatic
 * transport, whose client belongs to one item and keeps them, or through a client of your own with
 * Ktor's `HttpCookies` installed.
 *
 * The lazily created client lives for the resolver's lifetime, which is normally the process:
 * exactly how OkHttp and NSURLSession want to be held. A resolver with a shorter life closes
 * the client it created through [close] (it used to leak the engine's connection
 * and thread pools); a caller-supplied client stays the caller's to close, as everywhere else.
 */
public class KtorMediaIoResolver(
    private val client: HttpClient? = null,
    private val headers: Map<String, String> = emptyMap(),
    /** How long each reader that this resolver makes waits for the server. */
    private val policy: HttpReaderPolicy = HttpReaderPolicy(),
    /**
     * Where the readers keep the media and initialization segments of finished HLS and DASH
     * presentations, and plain files, between player lifetimes (#547), or null, the default, to keep none. The
     * store stays the caller's to close. `docs/segment-cache.md` has the whole rule.
     */
    private val segmentStore: SegmentStore? = null,
) : MediaIoResolver, AutoCloseable {

    private val owned = OwnedClient(client) { playerHttpClient() }

    override suspend fun resolve(uri: String): MediaIo? = resolve(uri, emptyMap())

    /** Per-item headers override this resolver's defaults, with case-insensitive HTTP names. */
    override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
        if (!uri.isHttpUri()) return null
        val shared = owned.get()
        val itemNames = headers.keys.map { it.lowercase() }.toSet()
        val merged = this.headers.filterKeys { it.lowercase() !in itemNames } + headers
        return try {
            val wanted = currentWantedBytes(uri)
            val live = currentLiveItem()
            val io = whileServerIsBusy(policy, uri) {
                KtorMediaIo.open(uri, shared, merged, policy.forLive(live), redirects = null, defaultHeaders = this.headers, reuse = segmentStore?.let { SegmentReuse(it) }, wanted = wanted, isLive = live?.isLive)
            }
            // A part of a file is no manifest.
            if (wanted != null) io else playableReader(io, currentItemKeys()).joined()
        } catch (failure: Throwable) {
            if (failure is CancellationException) currentCoroutineContext().ensureActive()
            // A close in the middle of the open fails it with an error of the client's own.
            if (owned.closed) throw closedResolver(failure)
            throw failure
        }
    }

    /**
     * Closes the client this resolver created, if it ever created one, and never the caller's own.
     * Idempotent. A [resolve] of an http or https address after it, or one that it interrupts,
     * throws an [IllegalStateException].
     */
    override fun close() {
        owned.close()
    }
}

private fun closedResolver(cause: Throwable? = null) = IllegalStateException("this KtorMediaIoResolver is closed, so it opens nothing", cause)

/**
 * The client of a resolver: [given], which the caller closes, or one that [make] makes at the first
 * use and [close] closes. The client and the closed flag change in one step, so no client is made
 * after a close and left open (#1336).
 */
@OptIn(ExperimentalAtomicApi::class)
internal class OwnedClient(private val given: HttpClient?, private val make: () -> HttpClient) {
    private class State(val made: HttpClient?, val closed: Boolean)

    private val state = AtomicReference(State(null, closed = false))

    val closed: Boolean get() = state.load().closed

    fun get(): HttpClient {
        while (true) {
            val now = state.load()
            if (now.closed) throw closedResolver()
            (given ?: now.made)?.let { return it }
            val made = make()
            if (state.compareAndSet(now, State(made, closed = false))) return made
            // Another resolve made one first, or a close came between.
            made.close()
        }
    }

    fun close() {
        state.exchange(State(null, closed = true)).made?.close()
    }
}

/**
 * [uri] as messages show it: the file name, with no host, query or fragment, as `MediaItem.label`
 * cuts it. Warnings and exceptions reach application logs, and a signed URL there is a leaked
 * credential.
 */
internal fun shownUri(uri: String): String = MediaItem(uri).label

/** A `Content-Range: bytes first-last/complete` header. [complete] is null for an unknown length. */
internal data class ContentRange(val first: Long, val last: Long, val complete: Long?)

/**
 * The range that the 206 [response] to a read from byte [from], to [until] or the end, holds.
 *
 * A browser hides `Content-Range` of another server unless that server exposes it, and
 * `Content-Length` it always shows. The length of an answer that runs to the end of the file gives its
 * place and its size, so it stands in for the hidden header (#1782). Null when nothing tells the range.
 */
private fun answeredRange(response: HttpResponse, from: Long, until: Long?): ContentRange? {
    val stated = response.headers[HttpHeaders.ContentRange]
    if (stated != null || !headersMayBeHidden) return parseContentRange(stated)
    return rangeByLength(statedLength(response), from, until)
}

/** The range that [length] bytes are, in answer to a read from byte [from], to [until] or the end. */
internal fun rangeByLength(length: Long?, from: Long, until: Long?): ContentRange? {
    if (length == null || length <= 0) return null
    val last = from + length - 1
    if (until != null && last > until) return null
    // All that was asked for says nothing of what lies after it. A shorter answer met the end of the file.
    return ContentRange(from, last, complete = (last + 1).takeIf { until == null || last < until })
}

/** Whether a jump inside a file of [contentType] is likely, which it is not in a playlist, a manifest or a text. */
private fun isWorthSeeking(contentType: String?): Boolean {
    val type = contentType?.lowercase() ?: return true
    return !type.startsWith("text/") && "mpegurl" !in type && "xml" !in type
}

/** Whether [length] is a limit that a server may set on one answer: a round number, or one byte more. */
internal fun isRound(length: Long): Boolean = listOf(length, length - 1).any { it > 0 && (it % 1000 == 0L || it % 1024 == 0L) }

/** How many bytes the server of [uri] has for [range], or for the whole file when that is null. Null when it does not say. */
private suspend fun lengthOf(
    http: HttpClient,
    uri: String,
    headers: Map<String, String>,
    related: RelatedRequests,
    range: String?,
    mark: HttpRequestBuilder.() -> Unit,
): Long? =
    try {
        withTimeoutOrNull(RANGE_PROOF_WAIT) {
            val told = related.told(uri, 0L, null)
            http.prepareGet(told?.uri ?: uri) {
                told?.send(this)
                mark()
                askWhereItLands()
                sendHeaders(headers, related)
                askForPlainBytes(headers)
                range?.let { header(HttpHeaders.Range, it) }
            }.execute { answer ->
                statedLength(answer).takeIf { answer.status == if (range == null) HttpStatusCode.OK else HttpStatusCode.PartialContent }
            }
        }
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

/** How long the open waits for what a second request proves of a server, while the first response is held. */
private val RANGE_PROOF_WAIT = 2.seconds

/** Parses [header] as RFC 9110, 14.4 defines a byte range, or returns null when it is missing or malformed. */
internal fun parseContentRange(header: String?): ContentRange? {
    val value = header?.trim() ?: return null
    if (!value.startsWith("bytes ", ignoreCase = true)) return null
    val spec = value.substring("bytes ".length).trim()
    val range = spec.substringBefore('/', missingDelimiterValue = "")
    val completeText = spec.substringAfter('/', missingDelimiterValue = "").trim()
    val first = range.substringBefore('-', missingDelimiterValue = "").trim().toLongOrNull() ?: return null
    val last = range.substringAfter('-', missingDelimiterValue = "").trim().toLongOrNull() ?: return null
    if (first < 0 || last < first) return null
    val complete = if (completeText == "*") null else completeText.toLongOrNull() ?: return null
    if (complete != null && last >= complete) return null
    return ContentRange(first, last, complete)
}
