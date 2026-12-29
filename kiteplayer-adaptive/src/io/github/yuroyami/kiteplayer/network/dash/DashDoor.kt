@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.DownloadedMedia
import io.github.yuroyami.kiteplayer.network.ContentSteering
import io.github.yuroyami.kiteplayer.network.StreamKeys
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SourceRefusal
import io.github.yuroyami.kiteplayer.network.smooth.SmoothDetection
import io.github.yuroyami.kiteplayer.network.smooth.SmoothHls
import io.github.yuroyami.kiteplayer.network.smooth.SmoothHlsMediaIo
import io.github.yuroyami.kiteplayer.network.smooth.SmoothManifestParser
import io.github.yuroyami.kiteplayer.network.xml.XmlLimits
import io.github.yuroyami.kiteplayer.network.xml.XmlMini
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import io.github.yuroyami.kiteplayer.uri.FileUri
import io.github.yuroyami.kiteplayer.network.RequestNotes
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.delay
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource

/**
 * Where the readers of one DASH item get their bytes: the client of `Dash.mediaItemFor` in
 * `kiteplayer-network`, or the reader a transport found the manifest with (#400).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class DashTransport(
    /** A reader of a URL the manifest names, with every redirect checked. */
    public val open: suspend (url: String) -> MediaIo,
    /** At most `limit` bytes of a URL, refused typed past it; `what` names it in messages. */
    public val fetch: suspend (url: String, limit: Long, what: String) -> ByteArray,
    /** The manifest fetched again from an address, the first one or the one its `Location` names, for a live presentation. */
    public val refetch: suspend (url: String) -> DashManifest,
    /** The `Date` header of a URL's response, which a live clock reads (#404), or null when it sends none. */
    public val date: suspend (url: String) -> String? = { null },
    /** How fast the network delivered the bytes of every reader [open] made, or null before it knows. */
    public val bitsPerSecond: () -> Long?,
    /** Called once, when the item's reader closes. */
    public val release: () -> Unit = {},
    /** The newest refusal of a request any reader [open] made, once (#453). */
    public val refusal: () -> SourceRefusal? = { null },
    /**
     * [open] for a URL the manifest named as a media or initialization segment, which the transport
     * may keep in a segment store (#547), or null, the default, for a transport with no store.
     */
    public val openSegment: (suspend (url: String) -> MediaIo)? = null,
    /**
     * [open] at a byte offset, `length` bytes of it when known, whose first request carries that
     * range (#619), or null, the default, for a transport that opens and then seeks.
     */
    public val openRange: (suspend (url: String, offset: Long, length: Long?) -> MediaIo)? = null,
    /** Whether the manifest was downloaded for offline playback, so its content steering is not asked (#1426). */
    public val downloaded: Boolean = false,
    /**
     * [open] for a segment that the server may still be writing (#1406): the reader hands on each
     * byte as it arrives, and the wait for bytes that are not made yet is not taken for a slow
     * network. Null, the default, for a transport that has nothing before a response is whole.
     */
    public val openArriving: (suspend (url: String) -> MediaIo)? = null,
    /** Told what each address is, or null for a transport that does not ask (#1578). */
    public val notes: RequestNotes? = null,
)

/**
 * [this] with every open and every fetch going through [failover] (#440), so a segment whose
 * location fails is read from another the manifest names. A moved address is judged by [policy]
 * as any other the manifest names.
 */
internal fun DashTransport.failingOver(failover: DashFailover, mpdUrl: String, policy: DashUrlPolicy): DashTransport {
    val inner = this
    fun checked(url: String, target: String): String {
        if (target == url) return url
        inner.notes?.same(target, url)
        return DashManifestParser.requireAllowed(mpdUrl, target, policy)
    }
    return DashTransport(
        open = { url -> failover.open(url) { target -> inner.open(checked(url, target)) } },
        fetch = { url, limit, what -> failover.open(url) { target -> inner.fetch(checked(url, target), limit, what) } },
        refetch = inner.refetch,
        date = inner.date,
        bitsPerSecond = inner.bitsPerSecond,
        release = inner.release,
        refusal = inner.refusal,
        openSegment = inner.openSegment?.let { segment ->
            { url -> failover.open(url) { target -> segment(checked(url, target)) } }
        },
        openRange = inner.openRange?.let { ranged ->
            { url, offset, length -> failover.open(url) { target -> ranged(checked(url, target), offset, length) } }
        },
        downloaded = inner.downloaded,
        openArriving = inner.openArriving?.let { arriving ->
            { url -> failover.open(url) { target -> arriving(checked(url, target)) } }
        },
        notes = inner.notes,
    )
}

/**
 * [failingOver], where [steering] says which location the segments come from (#1426). The service
 * is asked before anything opens, and again at the opens after its answer ran out.
 */
internal suspend fun DashTransport.steeredBy(
    steering: DashContentSteering?,
    failover: DashFailover,
    mpdUrl: String,
    policy: DashUrlPolicy,
): DashTransport {
    val routed = failingOver(failover, mpdUrl, policy)
    if (steering == null || downloaded) return routed
    failover.steer(steering.defaultServiceLocations)
    val opened = TimeSource.Monotonic.markNow()
    val steers = ContentSteering(
        address = steering.url,
        prefix = "_DASH_",
        pathway = failover::serviceLocation,
        bitsPerSecond = bitsPerSecond,
        open = { url -> open(DashManifestParser.requireAllowed(mpdUrl, url, policy)) },
        steer = failover::steer,
        elapsedMicros = { opened.elapsedNow().inWholeMicroseconds },
    )
    failover.beforeOpen = steers::touch
    steers.start()
    return DashTransport(
        open = routed.open,
        fetch = routed.fetch,
        refetch = routed.refetch,
        date = routed.date,
        bitsPerSecond = routed.bitsPerSecond,
        release = {
            steers.close()
            routed.release()
        },
        refusal = routed.refusal,
        openSegment = routed.openSegment,
        openRange = routed.openRange,
        openArriving = routed.openArriving,
        notes = routed.notes,
    )
}

/** [inner], which also calls [release] once when it closes. */
private class ReleasingMediaIo(private val inner: MediaIo, private val release: () -> Unit) : MediaIo {
    private var released = false
    override val size: Long? get() = inner.size
    override val seekable: Boolean get() = inner.seekable
    override val location: String? get() = inner.location
    override val contentType: String? get() = inner.contentType
    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = inner.read(into, offset, length)
    override suspend fun seek(position: Long) = inner.seek(position)
    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) = inner.setWarningSink(sink)
    override suspend fun openRelated(uri: String): MediaIo? = inner.openRelated(uri)
    override suspend fun openRelated(uri: String, offset: Long, length: Long?): MediaIo? = inner.openRelated(uri, offset, length)
    override fun takeRefusal(): SourceRefusal? = inner.takeRefusal()
    override fun networkBitsPerSecond(): Long? = inner.networkBitsPerSecond()

    override fun close() {
        if (released) return
        released = true
        try {
            inner.close()
        } finally {
            release()
        }
    }
}

/** Everything [io] reads, at most [limit] bytes of it, refused typed the moment it passes. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public suspend fun readAllBounded(io: MediaIo, limit: Long, what: String): ByteArray {
    io.size?.let { declared ->
        if (declared > limit) throw DashResponseTooLargeException("$what declares $declared bytes, and the ceiling is $limit")
    }
    val chunks = ArrayList<ByteArray>()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = io.read(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) {
            delay(1)
            continue
        }
        total += read
        if (total > limit) throw DashResponseTooLargeException("$what passed the $limit byte ceiling while reading")
        chunks += buffer.copyOf(read)
    }
    val out = ByteArray(total.toInt())
    var at = 0
    for (chunk in chunks) {
        chunk.copyInto(out, at)
        at += chunk.size
    }
    return out
}

/**
 * The DASH door without a transport: it recognises a manifest, decides how the manifest plays and
 * builds the reader, and a [DashTransport] makes every request. `kiteplayer-network` gives it Ktor's
 * requests, and the player in a Web Worker gives it synchronous ones (#546).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public object DashDoor {

    /** [body] parsed as the manifest at [mpdUrl], under a length limit that never refuses what [maxManifestBytes] accepted. */
    public fun manifest(body: ByteArray, mpdUrl: String, policy: DashUrlPolicy, maxManifestBytes: Long): DashManifest {
        // UTF-8 never decodes to more UTF-16 code units than it had bytes, so a length limit
        // equal to the byte ceiling never refuses what the fetch accepted.
        val lengthLimit = maxManifestBytes.coerceIn(XmlMini.MAX_LENGTH.toLong(), Int.MAX_VALUE.toLong()).toInt()
        return DashManifestParser.parse(body.decodeToString(), mpdUrl, policy, XmlLimits(maxLength = lengthLimit))
    }

    /**
     * [manifest] with the Periods that it names by `xlink:href` loaded through [fetch], or left out when they give nothing (#1584).
     * Those of a finished film that are loaded on request load when they are about to play.
     */
    public suspend fun withRemotePeriods(
        manifest: DashManifest,
        mpdUrl: String,
        policy: DashUrlPolicy,
        fetch: (suspend (url: String, limit: Long, what: String) -> ByteArray)?,
        keys: StreamKeys? = null,
    ): DashManifest = DashRemotePeriods(policy, RemoteAnswers.of(mpdUrl), fetch) { it.openedWith(keys) }.load(manifest)

    /**
     * The reader that plays the manifest [io] has just begun to answer with, or null when the
     * answer is not a manifest (#400). A manifest is recognised by its content type, by a path that
     * ends in `.mpd`, or, when the type leaves room for one, by its root element, which `peek`
     * reads and [io] then keeps for the backend.
     *
     * The manifest plays under [policy], with its relative addresses resolved against the address
     * the manifest came from after its redirects. Its segments and its refetches open through
     * [open], which answers null for an address it does not take and judges every redirect itself.
     * [dateOf] reads the `Date` header of a reader that [open] made. The returned reader closes
     * [io] with it. [openSegment] is [open] for a segment the manifest named, when the transport
     * keeps segments in a store (#547). [openRange] is [open] at a byte offset whose first request
     * carries the range (#619), or null to open and seek. [openArriving] is [open] for a segment
     * the server may still be writing (#1406), or null for a transport that gives nothing before a
     * response is whole; such a segment is then listed only once it is complete.
     *
     * A Smooth Streaming client manifest plays through the same door (#700). It is recognised by
     * its content type, by a path that ends in `.ism/Manifest` or `.isml/Manifest`, or by its root
     * element, `SmoothStreamingMedia`.
     *
     * [itemKeys] are the keys of the item, or null for an item with none. Protected MP4 plays with
     * them, and a set that they do not open is left out (#1514). They change nothing for Smooth Streaming.
     * [notes] learns what each address of the presentation is (#1578).
     */
    public suspend fun readerIfManifest(
        io: MediaIo,
        peek: suspend (bytes: Int) -> ByteArray,
        open: suspend (url: String) -> MediaIo?,
        dateOf: (MediaIo) -> String?,
        policy: DashUrlPolicy = DashUrlPolicy.Default,
        maxManifestBytes: Long = MAX_MANIFEST_BYTES,
        maxSegmentBytes: Long = MAX_SEGMENT_BYTES,
        openSegment: (suspend (url: String) -> MediaIo?)? = null,
        openRange: (suspend (url: String, offset: Long, length: Long?) -> MediaIo?)? = null,
        openArriving: (suspend (url: String) -> MediaIo?)? = null,
        itemKeys: ItemKeys? = null,
        notes: RequestNotes? = null,
    ): MediaIo? {
        val location = io.location
        var smooth = SmoothDetection.declared(io.contentType, location)
        if (!smooth && !DashDetection.declared(io.contentType, location)) {
            if (!DashDetection.worthSniffing(io.contentType)) return null
            val head = peek(DashDetection.SNIFF_BYTES)
            when (DashDetection.rootElement(head, head.size)) {
                "MPD" -> Unit
                SmoothManifestParser.ROOT -> smooth = true
                else -> return null
            }
        }
        val mpdUrl = requireNotNull(location) { "a reader with no address cannot be a DASH manifest" }
        val shown = shownUri(mpdUrl)
        DashManifestParser.requireAllowedScheme(mpdUrl, policy)
        suspend fun openChecked(url: String): MediaIo =
            open(url) ?: throw DashUrlRefusedException("${shownUri(url)} is not an http or https address")
        notes?.format(if (smooth) "s" else "d")
        if (smooth) {
            return smoothReader(
                io, mpdUrl, policy, maxManifestBytes, ::openChecked,
                openSegment?.let { segment ->
                    { url -> segment(url) ?: throw DashUrlRefusedException("${shownUri(url)} is not an http or https address") }
                },
                notes,
            )
        }
        val keys = itemKeys?.let { StreamKeys(it, mpdUrl) }
        val manifest = manifest(readAllBounded(io, maxManifestBytes, "the manifest at $shown"), mpdUrl, policy, maxManifestBytes).openedWith(keys).let { read ->
            // A downloaded film asks for no ad.
            val fetch: suspend (String, Long, String) -> ByteArray = { url, limit, what -> openChecked(url).use { readAllBounded(it, limit, what) } }
            withRemotePeriods(read, mpdUrl, policy, fetch.takeIf { (io as? DownloadedMedia)?.isDownloaded != true }, keys)
        }
        val route = route(mpdUrl, manifest, policy, maxSegmentBytes, keys)
        return route.reader(
            DashTransport(
                open = ::openChecked,
                fetch = { url, limit, what -> openChecked(url).use { readAllBounded(it, limit, what) } },
                refetch = { url ->
                    // Parsed against where the refresh landed after its redirects, as the first
                    // open is, so its relative addresses name the server's new place (#741).
                    openChecked(url).use { reader ->
                        val body = readAllBounded(reader, maxManifestBytes, "the manifest at ${shownUri(url)}")
                        manifest(body, reader.location ?: url, policy, maxManifestBytes).openedWith(keys)
                    }
                },
                date = { url -> openChecked(url).use(dateOf) },
                bitsPerSecond = io::networkBitsPerSecond,
                release = io::close,
                // Every reader this item opens goes through [io], which collects their refusals.
                refusal = io::takeRefusal,
                openSegment = openSegment?.let { segment ->
                    { url -> segment(url) ?: throw DashUrlRefusedException("${shownUri(url)} is not an http or https address") }
                },
                openRange = openRange?.let { ranged ->
                    { url, offset, length ->
                        ranged(url, offset, length) ?: throw DashUrlRefusedException("${shownUri(url)} is not an http or https address")
                    }
                },
                downloaded = (io as? DownloadedMedia)?.isDownloaded == true,
                openArriving = openArriving?.let { arriving ->
                    { url -> arriving(url) ?: throw DashUrlRefusedException("${shownUri(url)} is not an http or https address") }
                },
                notes = notes,
            ),
        )
    }

    /**
     * [readerIfManifest] for [io], the reader of a file on disk, whose [MediaIo.openRelated] opens the files
     * beside it (#1901). The manifest may name only files that [io] opens.
     */
    public suspend fun readerIfManifestInFolder(io: MediaIo, peek: suspend (bytes: Int) -> ByteArray, itemKeys: ItemKeys?): MediaIo? {
        val path = FileUri.localPath(io.location ?: return null) ?: return null
        // The manifest and its policy speak of http addresses, so the folder stands behind a made-up one.
        val address = FOLDER_ORIGIN + "/" + escaped(path.replace('\\', '/').removePrefix("/"))
        val manifest = object : MediaIo by io {
            override val location: String get() = address
        }
        return readerIfManifest(
            io = manifest,
            peek = peek,
            open = { url -> if (url.startsWith("$FOLDER_ORIGIN/")) io.openRelated("file://" + url.removePrefix(FOLDER_ORIGIN)) else null },
            dateOf = { null },
            policy = DashUrlPolicy.SameOrigin,
            itemKeys = itemKeys,
        )
    }

    private const val FOLDER_ORIGIN = "http://kite-folder.invalid"

    /** [path] as the path of an address: each byte that is no plain letter, digit or sign as `%XX`. */
    private fun escaped(path: String): String = buildString {
        for (byte in path.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            if (value < 0x80 && (value.toChar().isLetterOrDigit() || value.toChar() in "-._~/:")) {
                append(value.toChar())
            } else {
                append('%').append(value.toString(16).uppercase().padStart(2, '0'))
            }
        }
    }

    /**
     * The reader of the Smooth Streaming client manifest that [io] answers with (#700). The manifest
     * plays through the HLS path, as a DASH one does, and every fragment is fetched through [open], or
     * through [openSegment] once the presentation has ended. A manifest with a `ProtectionHeader`
     * is refused with [PlaybackError.DrmUnsupported] before any reader exists.
     */
    private suspend fun smoothReader(
        io: MediaIo,
        url: String,
        policy: DashUrlPolicy,
        maxManifestBytes: Long,
        open: suspend (String) -> MediaIo,
        openSegment: (suspend (String) -> MediaIo)?,
        notes: RequestNotes?,
    ): MediaIo {
        val limits = XmlLimits(maxLength = maxManifestBytes.coerceIn(XmlMini.MAX_LENGTH.toLong(), Int.MAX_VALUE.toLong()).toInt())
        val manifest = SmoothManifestParser.parse(readAllBounded(io, maxManifestBytes, "the manifest at ${shownUri(url)}").decodeToString(), limits)
        manifest.protectionSystems.firstOrNull()?.let { id ->
            // Digital rights management is out of scope by decision, so the refusal is the typed one (#624).
            throw PlaybackException(PlaybackError.DrmUnsupported(url, drmSystemOfScheme("urn:uuid:$id") ?: id))
        }
        val presentation = SmoothHls.presentation(manifest, url)
        return SmoothHlsMediaIo(
            presentation = presentation,
            manifest = manifest,
            manifestUrl = url,
            policy = policy,
            open = open,
            refetch = if (manifest.isLive) {
                { address -> open(address).use { SmoothManifestParser.parse(readAllBounded(it, maxManifestBytes, "the manifest at ${shownUri(address)}").decodeToString(), limits) } }
            } else {
                null
            },
            nowMicros = ::wallClockMicros,
            bitsPerSecond = io::networkBitsPerSecond,
            release = io::close,
            refusal = io::takeRefusal,
            openSegment = openSegment,
            notes = notes,
        )
    }

    /**
     * Digital rights management is out of scope by decision (#404), and the keys of an item open
     * what they can before this looks (#1514). An encrypted set beside a
     * clear one of its kind is left out; a Period with nothing clear to show is refused, not
     * decoded to noise. A film whose every picture is encrypted is refused too: clear sound
     * alone played over a black picture, and nothing told the viewer why (#1157).
     */
    internal fun refuseProtected(mpdUrl: String, manifest: DashManifest) {
        for ((index, each) in manifest.periods.withIndex()) {
            val (system, keyId) = each.protection() ?: continue
            // The item has keys, and this one would have opened a set.
            if (keyId != null) throw PlaybackException(PlaybackError.DrmKeyMissing(mpdUrl, keyId))
            // The typed refusal the HLS path gives too, so an app tells protection apart (#624).
            throw PlaybackException(PlaybackError.DrmUnsupported(mpdUrl, system + (if (manifest.periods.size > 1) " in Period ${index + 1}" else "")))
        }
    }

    /**
     * How [manifest] plays: through the HLS path when HLS can carry its Periods, otherwise as one
     * stream. Every refusal happens here, before any reader exists. [keys] are those that opened
     * protected sets of [manifest], or null.
     */
    public fun route(mpdUrl: String, manifest: DashManifest, policy: DashUrlPolicy, maxSegmentBytes: Long, keys: StreamKeys? = null): DashRoute {
        // A Period with no picture and no sound, an xlink-only ad slot among them, is left out
        // rather than refusing the whole presentation (#751).
        @Suppress("NAME_SHADOWING")
        val whole = manifest.withoutEmptyPeriods().let { read ->
            // Only the HLS path opens a slot in a part of its own.
            if (DashHls.carries(read)) read else read.withoutSlots()
        }
        // What plays before a protected Period plays, and only the HLS path can say what follows it (#1522).
        @Suppress("NAME_SHADOWING")
        val manifest = whole.untilProtected()
        val period = manifest.periods.firstOrNull()
            ?: throw IllegalArgumentException("${shownUri(mpdUrl)} has no Period")
        refuseProtected(mpdUrl, manifest)
        fun hls(of: DashManifest): HlsRoute {
            // Built here, so a manifest whose playlists cannot be written is refused before any open.
            // Every Period plays, joined onto the tracks of its stream run's widest Period (#403, #1018).
            of.periodTimings()
            return HlsRoute(mpdUrl, of, DashHls.presentation(of.periods.first(), live = of.isDynamic), policy, keys)
        }
        if (DashHls.carries(manifest)) return hls(manifest)
        // One file for each representation, with no index named: each is played by the index it has (#1327).
        val indexed = manifest.withFilesIndexed(mpdUrl).takeIf { it !== manifest && DashHls.carries(it) }
        // The kinds of media and the qualities that a single file of the first Period cannot give.
        val sets = DashHls.offered(period).map { it.value }.filter { it.isVideo() || it.isAudio() }
        if (indexed != null && (manifest.periods.size > 1 || sets.any { it.isVideo() } && sets.any { it.isAudio() && !it.isVideo() })) return hls(indexed)
        refuseProtected(mpdUrl, whole)
        // Refused, not truncated: the one-stream reader byte-concatenates ONE Period's segments,
        // and silently playing period one of an ad-stitched presentation looked like a player that
        // stops after the pre-roll.
        if (manifest.periods.size > 1) {
            throw DashUnsupportedException(
                "${shownUri(mpdUrl)} has ${manifest.periods.size} Periods in a container the HLS path does not take, " +
                    "and the one-stream reader plays exactly one",
            )
        }
        val video = period.adaptationSets.firstOrNull { it.isVideo() && !it.isProtected }
        // Merging two elementary streams is not a byte concatenation, so separate audio would be
        // lost. Refused typed rather than played silent.
        if (video != null && period.adaptationSets.any { it !== video && it.isAudio() && !it.isProtected }) {
            throw DashUnsupportedException(
                "${shownUri(mpdUrl)} carries its audio in a separate adaptation set, and this tier plays " +
                    "one set, so its video would play silent",
            )
        }
        val adaptationSet = video
            ?: period.adaptationSets.firstOrNull { !it.isProtected }
            ?: throw IllegalArgumentException("${shownUri(mpdUrl)} has no AdaptationSet")
        val representation = adaptationSet.representations.maxByOrNull { it.bandwidth }
            ?: throw IllegalArgumentException("${shownUri(mpdUrl)} has no Representation")
        if (manifest.isDynamic) {
            throw DashUnsupportedException("${shownUri(mpdUrl)} is live, and this tier plays on-demand presentations only")
        }
        if (representation.segmentTemplate == null && representation.segmentUrls.isEmpty()) {
            // One file at the representation's base URL. The base is the manifest itself when no
            // BaseURL names the media, and then there is nothing to play.
            val file = representation.baseUrl
            require(file != mpdUrl) { "${shownUri(mpdUrl)} names no media for representation ${representation.id}" }
            val single = FileRoute(file, Failover(mpdUrl, manifest.alternativeBaseUrls, policy, manifest.contentSteering))
            return if (indexed != null && sets.sumOf { it.representations.size } > 1) LadderOrFileRoute(hls(indexed), single) else single
        }
        // The plan itself is immutable and shared by every reader the route makes.
        return SegmentsRoute(
            DashManifestParser.segmentPlan(manifest, period, representation, policy),
            maxSegmentBytes,
            Failover(mpdUrl, manifest.alternativeBaseUrls, policy, manifest.contentSteering),
        )
    }

    /**
     * Throws [DashUrlRefusedException] when [policy] does not let a request of the door, shown as
     * [shown], be redirected to an address of [toScheme] and [toOrigin]. The manifest's own scheme
     * and origin are what a downgrade and [DashUrlPolicy.sameOriginOnly] are measured against. An
     * origin is the scheme, host and port as the transport connects to them.
     */
    public fun requireRedirectAllowed(
        policy: DashUrlPolicy,
        shown: String,
        manifestScheme: String,
        manifestOrigin: String,
        toScheme: String,
        toOrigin: String,
    ) {
        if (toScheme !in policy.allowedSchemes) {
            throw DashUrlRefusedException(
                "$shown redirects to scheme '$toScheme', which is not in ${policy.allowedSchemes.sorted()}",
            )
        }
        if (!policy.allowSchemeDowngrade && manifestScheme == "https" && toScheme != "https") {
            throw DashUrlRefusedException(
                "$shown, from an https manifest, redirects over '$toScheme'; set " +
                    "DashUrlPolicy(allowSchemeDowngrade = true) if that is genuinely intended",
            )
        }
        if (policy.sameOriginOnly && toOrigin != manifestOrigin) {
            throw DashUrlRefusedException(
                "$shown redirects to $toOrigin, and this policy is sameOriginOnly for $manifestOrigin",
            )
        }
    }

    /** What a reader needs to fail over between a manifest's locations: a fresh [DashFailover] per open. */
    private class Failover(
        val mpdUrl: String,
        val alternatives: List<DashBaseUrls>,
        val policy: DashUrlPolicy,
        val steering: DashContentSteering?,
    ) {
        suspend fun over(transport: DashTransport): DashTransport =
            if (alternatives.isEmpty()) transport else transport.steeredBy(steering, DashFailover(alternatives), mpdUrl, policy)
    }

    /** One way a manifest plays, decided once; [reader] makes the reader of one open over a [DashTransport]. */
    public interface DashRoute {
        public suspend fun reader(transport: DashTransport): MediaIo
    }

    /** Through the HLS path: the reader stands in for an HLS master playlist. */
    private class HlsRoute(
        private val mpdUrl: String,
        private val manifest: DashManifest,
        private val presentation: DashHlsPresentation,
        private val policy: DashUrlPolicy,
        private val keys: StreamKeys?,
    ) : DashRoute {
        /** The address of the first variant's playlist. */
        val firstPlaylist: String get() = presentation.tracks.first().address

        override suspend fun reader(transport: DashTransport): MediaIo {
            // A live manifest fetched again may name its locations anew, and the reader keeps
            // the one it moved to for a base it still names.
            val failover = DashFailover(manifest.alternativeBaseUrls)
            val routed = if (manifest.isDynamic || manifest.alternativeBaseUrls.isNotEmpty()) {
                transport.steeredBy(manifest.contentSteering, failover, mpdUrl, policy)
            } else {
                transport
            }
            return reader(routed, failover)
        }

        private suspend fun reader(transport: DashTransport, failover: DashFailover): MediaIo {
            // The first stream run's tracks come from its widest Period (#1018). Its master is
            // written before any initialization is read, so the manifest's attributes alone decide it.
            val standIn = if (!manifest.isDynamic && manifest.periods.size > 1) {
                DashRuns.plan(manifest) { _, _, _ -> null }.first().standIn.takeIf { it.period !== manifest.periods.first() }
            } else {
                null
            }
            return reader(transport, failover, standIn)
        }

        private fun reader(transport: DashTransport, failover: DashFailover, standIn: DashPeriodTiming?): MediaIo = DashHlsMediaIo(
            presentation = standIn?.let { DashHls.presentation(it.period, live = false) } ?: presentation,
            standIn = standIn,
            manifest = manifest,
            manifestUrl = mpdUrl,
            policy = policy,
            openUrl = transport.open,
            onManifest = { fresh -> failover.update(fresh.alternativeBaseUrls) },
            refetch = if (manifest.isDynamic) transport.refetch else null,
            nowMicros = ::wallClockMicros,
            elapsedMicros = TimeSource.Monotonic.markNow().let { opened -> { opened.elapsedNow().inWholeMicroseconds } },
            fetchDate = transport.date,
            bitsPerSecond = transport.bitsPerSecond,
            release = transport.release,
            refusal = transport.refusal,
            openSegment = transport.openSegment,
            openRange = transport.openRange,
            openArriving = transport.openArriving,
            notes = transport.notes,
            keys = keys,
            fetchPeriods = transport.fetch.takeIf { !transport.downloaded },
        )
    }

    /**
     * Files that each hold the whole programme, one for each quality (#1327): through the HLS path
     * when the first has a segment index, so the quality changes, and otherwise the best file alone,
     * because a file with no index, such as a plain MP4, plays only as itself.
     */
    private class LadderOrFileRoute(private val ladder: HlsRoute, private val file: FileRoute) : DashRoute {
        override suspend fun reader(transport: DashTransport): MediaIo {
            val reader = ladder.reader(transport)
            try {
                val first = ladder.firstPlaylist
                checkNotNull(reader.openRelated(first)) { "no playlist at $first" }.close()
                return reader
            } catch (refused: DashUnsupportedException) {
                KiteLog.log("KiteDash", "the files play without quality changes: ${refused.message}")
            } catch (refused: IllegalArgumentException) {
                KiteLog.log("KiteDash", "the files play without quality changes: ${refused.message}")
            }
            // Dropped and not closed: closing it would release the transport, and it holds no other reader.
            return file.reader(transport)
        }
    }

    /** One file, read with range requests, so it seeks. */
    private class FileRoute(private val url: String, private val failover: Failover) : DashRoute {
        override suspend fun reader(transport: DashTransport): MediaIo {
            // These routes play only a presentation that has ended, whose segments a store may keep (#547).
            val routed = failover.over(transport)
            return ReleasingMediaIo((routed.openSegment ?: routed.open)(url), transport.release)
        }
    }

    /** One representation's segments as one forward stream. */
    private class SegmentsRoute(private val plan: DashSegmentPlan, private val maxSegmentBytes: Long, private val failover: Failover) : DashRoute {
        override suspend fun reader(transport: DashTransport): MediaIo {
            val routed = failover.over(transport)
            val stored = routed.openSegment
            return ReleasingMediaIo(
                DashMediaIo(plan) { url ->
                    val what = "the segment at ${shownUri(url)}"
                    if (stored == null) routed.fetch(url, maxSegmentBytes, what) else stored(url).use { readAllBounded(it, maxSegmentBytes, what) }
                },
                transport.release,
            )
        }
    }

    /** The time of day, in microseconds since 1970 UTC, which a live manifest's clock counts from. */
    @OptIn(ExperimentalTime::class)
    private fun wallClockMicros(): Long {
        val now = Clock.System.now()
        return now.epochSeconds * 1_000_000 + now.nanosecondsOfSecond / 1_000
    }
}

/** [uri] as a message may show it: with no credentials and no query. */
internal fun shownUri(uri: String): String = MediaItem(uri).label

/** The DRM system a `ContentProtection` scheme names, by its common name, or null for a scheme that names none. */
internal fun drmSystemOfScheme(scheme: String): String? = when (scheme.lowercase()) {
    "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" -> "Widevine"
    "urn:uuid:9a04f079-9840-4286-ab92-e65be0885f95", "urn:uuid:79f0049a-4098-8642-ab92-e65be0885f95" -> "PlayReady"
    "urn:uuid:94ce86fb-07ff-4f43-adb8-93d2fa968ca2" -> "FairPlay"
    "urn:uuid:e2719d58-a985-b3c9-781a-b030af78d30e" -> "ClearKey"
    else -> null
}
