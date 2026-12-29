package io.github.yuroyami.kiteplayer.network.smooth

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SourceRefusal
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Rewrite
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.network.dash.DashAdaptationSet
import io.github.yuroyami.kiteplayer.network.RequestNotes
import io.github.yuroyami.kiteplayer.network.STAND_IN_SMOOTH
import io.github.yuroyami.kiteplayer.network.dash.DashHls
import io.github.yuroyami.kiteplayer.network.dash.DashHlsMediaIo
import io.github.yuroyami.kiteplayer.network.dash.DashHlsPresentation
import io.github.yuroyami.kiteplayer.network.dash.DashHlsTrack
import io.github.yuroyami.kiteplayer.network.dash.DashManifestParser
import io.github.yuroyami.kiteplayer.network.dash.DashPeriod
import io.github.yuroyami.kiteplayer.network.dash.DashRepresentation
import io.github.yuroyami.kiteplayer.network.dash.DashSegmentTemplate
import io.github.yuroyami.kiteplayer.network.dash.DashTimedPlan
import io.github.yuroyami.kiteplayer.network.dash.DashTimedSegment
import io.github.yuroyami.kiteplayer.network.dash.DashTimelineEntry
import io.github.yuroyami.kiteplayer.network.dash.DashTrackGoneException
import io.github.yuroyami.kiteplayer.network.dash.DashUnsupportedException
import io.github.yuroyami.kiteplayer.network.dash.DashUrlPolicy
import io.github.yuroyami.kiteplayer.network.dash.LASTING_REFRESH_FAILURES
import io.github.yuroyami.kiteplayer.network.dash.MAX_SEGMENT_BYTES
import io.github.yuroyami.kiteplayer.network.dash.manifestAway
import io.github.yuroyami.kiteplayer.network.dash.playlist
import io.github.yuroyami.kiteplayer.network.dash.readAllBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where one HLS track of the stand-in comes from: a quality level of a stream, and its codec. */
internal class SmoothBinding(val stream: Int, val level: Int, val codec: SmoothCodec) {
    /** The track of [SmoothCodec.init], which every fragment of the level is written for. */
    val track: Fmp4.Track = Fmp4.tracks(codec.init).first()
}

/** A Smooth Streaming presentation as the HLS stand-in of the DASH reader, and where each of its tracks comes from. */
internal class SmoothPresentation(val hls: DashHlsPresentation, val bindings: Map<String, SmoothBinding>)

internal object SmoothHls {

    /**
     * The HLS stand-in for [manifest], written as the DASH reader writes one: each video quality
     * level a variant, each audio stream a rendition. A level in a codec the reader cannot describe
     * is left out, and so is a text stream.
     *
     * @throws DashUnsupportedException when no picture and no sound is left
     */
    fun presentation(manifest: SmoothManifest, manifestUrl: String): SmoothPresentation {
        val sets = ArrayList<DashAdaptationSet>()
        val levels = ArrayList<List<SmoothBinding>>()
        for ((index, stream) in manifest.streams.withIndex()) {
            if (stream.type != "video" && stream.type != "audio") continue
            val described = stream.levels.withIndex().mapNotNull { (at, level) ->
                SmoothInit.describe(stream, level)?.let { SmoothBinding(index, at, it) }
            }
            if (described.isEmpty()) continue
            val timeline = stream.chunks.map { DashTimelineEntry(it.start, it.duration, 0) }
            sets += DashAdaptationSet(
                contentType = stream.type,
                mimeType = "${stream.type}/mp4",
                segmentTemplate = null,
                representations = described.map { binding ->
                    val level = stream.levels[binding.level]
                    DashRepresentation(
                        id = "$index-${binding.level}",
                        bandwidth = level.bitrate,
                        codecs = binding.codec.codecs,
                        mimeType = "${stream.type}/mp4",
                        width = level.width.takeIf { stream.type == "video" },
                        height = level.height.takeIf { stream.type == "video" },
                        baseUrl = manifestUrl,
                        segmentTemplate = DashSegmentTemplate(null, stream.url, 0, stream.timescale, null, timeline),
                        segmentUrls = emptyList(),
                        initializationUrl = null,
                        audioChannels = binding.codec.channels,
                    )
                },
                lang = stream.language,
                id = stream.name,
            )
            levels += described
        }
        if (sets.isEmpty()) {
            val codecs = manifest.streams.flatMap { stream -> stream.levels.map { "${stream.type} ${it.fourCC}" } }.distinct()
            throw DashUnsupportedException("${shown(manifestUrl)} has no stream in H.264 or AAC: $codecs")
        }
        val hls = DashHls.presentation(DashPeriod(manifestUrl, null, sets), live = manifest.isLive, thumbnails = false, source = STAND_IN_SMOOTH)
        val bindings = hls.tracks.associate { it.address to levels[it.setIndex][it.representationIndex] }
        return SmoothPresentation(hls, bindings)
    }

    /**
     * The address of the fragment of [level] in [stream] that starts at [start], against
     * [manifestUrl]. A manifest at an address that ends in `.ism` names its fragments under it.
     */
    fun fragmentUrl(manifestUrl: String, stream: SmoothStream, level: SmoothLevel, start: Long, policy: DashUrlPolicy): String {
        val reference = stream.url
            .replace("{bitrate}", level.bitrate.toString()).replace("{Bitrate}", level.bitrate.toString())
            .replace("{start time}", start.toString()).replace("{start_time}", start.toString())
            .replace("{CustomAttributes}", level.customAttributes.joinToString(",") { (name, value) -> "$name=$value" })
        val path = manifestUrl.substringBefore('#').substringBefore('?').lowercase()
        val base = if (path.endsWith(".ism") || path.endsWith(".isml")) manifestUrl.substringBefore('#').substringBefore('?') + "/" else manifestUrl
        return DashManifestParser.resolveUrl(base, reference, policy)
    }

    /** [uri] as a message may show it: with no credentials and no query. */
    fun shown(uri: String): String = io.github.yuroyami.kiteplayer.MediaItem(uri).label
}

/**
 * The reader of a Smooth Streaming item played as HLS (#700). It reads as the master playlist of
 * the stand-in, and answers each media playlist, each initialization and each fragment at an
 * address of the stand-in's own host. A playlist names the fragments of its quality level by their
 * start in the manifest.
 *
 * Each fragment is fetched through [open] and written again with [Fmp4Rewrite], so that it states
 * the start the manifest gives it as its decode time and the track of its initialization. The
 * reader does not read a time from inside the fragment. An initialization is written from the
 * level's `CodecPrivateData` by [SmoothInit].
 *
 * A live manifest is fetched again through [refetch] when FFmpeg loads a playlist and the newest
 * fragment's length has passed since the last fetch, as a live DASH manifest is after its minimum
 * update period. Its window is the fragments it lists, within its `DVRWindowLength`, and the media
 * sequence stays continuous across fetches. A fetch that says the presentation is no longer live
 * ends each playlist.
 */
internal class SmoothHlsMediaIo(
    private val presentation: SmoothPresentation,
    private var manifest: SmoothManifest,
    private val manifestUrl: String,
    private val policy: DashUrlPolicy,
    private val open: suspend (String) -> MediaIo,
    private val refetch: (suspend (String) -> SmoothManifest)?,
    private val nowMicros: () -> Long,
    private val bitsPerSecond: () -> Long? = { null },
    /** Called once when this reader closes, for what its fragment readers depend on, such as the client. */
    private val release: () -> Unit = {},
    /** The newest refusal of a request a reader of this item made, once. */
    private val refusal: () -> SourceRefusal? = { null },
    /** A reader of a fragment that the transport may keep in a segment store (#547), or null. Only a presentation that has ended uses it. */
    private val openSegment: (suspend (String) -> MediaIo)? = null,
    /** Told what each address is, or null (#1578). */
    private val notes: RequestNotes? = null,
) : MediaIo {

    private val master = presentation.hls.master.encodeToByteArray()
    private var position = 0
    private var closed = false
    private var warningSink: (PlaybackWarning) -> Unit = {}

    /** How many fetches of the live manifest failed since the last good one. */
    private var failedRefreshes = 0
    private val lock = Mutex()
    private val written = HashMap<String, String>()
    private val sequences = HashMap<String, DashHlsMediaIo.LiveSequence>()
    private var fetchedAtMicros = nowMicros()
    private val live = manifest.isLive

    override val size: Long get() = master.size.toLong()
    override val seekable: Boolean get() = true
    override val location: String get() = presentation.hls.masterAddress
    override val contentType: String get() = DashHlsMediaIo.HLS_MEDIA_TYPE

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IllegalStateException("read after close")
        if (length == 0) return 0
        if (position >= master.size) return -1
        val count = minOf(length, master.size - position)
        master.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun seek(position: Long) {
        require(position in 0L..size) { "seek to $position outside 0..$size" }
        this.position = position.toInt()
    }

    override fun setWarningSink(sink: (PlaybackWarning) -> Unit) {
        warningSink = sink
    }

    override fun networkBitsPerSecond(): Long? = bitsPerSecond()

    override fun takeRefusal(): SourceRefusal? = refusal()

    override suspend fun openRelated(uri: String): MediaIo? {
        if (closed) throw IllegalStateException("openRelated after close")
        if (uri == presentation.hls.masterAddress) return Memory(master, uri, DashHlsMediaIo.HLS_MEDIA_TYPE)
        presentation.hls.track(uri)?.let { track ->
            return Memory(playlist(track).also { notes?.playlist(track, it) }.encodeToByteArray(), uri, DashHlsMediaIo.HLS_MEDIA_TYPE)
        }
        val trackAddress = uri.substringBeforeLast('/') + ".m3u8"
        val binding = presentation.bindings[trackAddress] ?: return null
        val name = uri.substringAfterLast('/')
        if (name == INIT) return Memory(binding.codec.init, uri, null)
        val start = name.removeSuffix(FRAGMENT).toLongOrNull()?.takeIf { name.endsWith(FRAGMENT) } ?: return null
        return Memory(fragment(binding, start, uri), uri, null)
    }

    override fun close() {
        if (closed) return
        closed = true
        release()
    }

    /** The media playlist of [track] as it stands now. */
    private suspend fun playlist(track: DashHlsTrack): String = lock.withLock {
        val binding = presentation.bindings.getValue(track.address)
        if (!live) return@withLock written.getOrPut(track.address) { DashHls.mediaPlaylist(plan(track, binding), live = false) }
        refreshIfDue()
        val plan = plan(track, binding)
        val sequence = sequences.getOrPut(track.address) { DashHlsMediaIo.LiveSequence() }.first(plan)
        DashHls.mediaPlaylist(plan, live = true, sequence = sequence, ended = !manifest.isLive)
    }

    /** The fragments of [binding] that the manifest lists now, within its window, under the stand-in's own addresses. */
    private fun plan(track: DashHlsTrack, binding: SmoothBinding): DashTimedPlan {
        val stream = streamOf(track, binding)
        var chunks = stream.chunks
        val window = manifest.dvrWindowTicks
        if (manifest.isLive && window != null && chunks.isNotEmpty()) {
            val edge = chunks.last().let { it.start + it.duration }
            chunks = chunks.filter { it.start + it.duration > edge - window }
        }
        val root = track.address.removeSuffix(".m3u8")
        val segments = chunks.mapIndexed { index, chunk ->
            DashTimedSegment(
                "$root/${chunk.start}$FRAGMENT", null, index.toLong(),
                Fmp4Rewrite.micros(chunk.start, stream.timescale), Fmp4Rewrite.micros(chunk.duration, stream.timescale).coerceAtLeast(1),
            )
        }
        return DashTimedPlan("$root/$INIT", null, segments)
    }

    /** The stream of [binding] in the manifest as it stands now, which a live fetch may have changed. */
    private fun streamOf(track: DashHlsTrack, binding: SmoothBinding): SmoothStream {
        val stream = manifest.streams.getOrNull(binding.stream)
        if (stream == null || stream.type != track.set.contentType || binding.level >= stream.levels.size) {
            val detail = "the live manifest no longer has the ${track.set.contentType} stream ${track.set.id ?: binding.stream} at level ${binding.level}"
            warningSink(PlaybackWarning.SegmentSkipped(track.address, detail))
            throw DashTrackGoneException(detail)
        }
        return stream
    }

    /**
     * The fragment of [binding] that starts at [start], written for its initialization with
     * [start] as its decode time. A time the fragment states itself is replaced.
     */
    private suspend fun fragment(binding: SmoothBinding, start: Long, listed: String): ByteArray {
        val (stream, level) = lock.withLock {
            val stream = manifest.streams.getOrNull(binding.stream) ?: throw DashTrackGoneException("the stream ${binding.stream} is gone")
            stream to (stream.levels.getOrNull(binding.level) ?: throw DashTrackGoneException("the level ${binding.level} is gone"))
        }
        val url = DashManifestParser.requireAllowed(manifestUrl, SmoothHls.fragmentUrl(manifestUrl, stream, level, start, policy), policy)
        notes?.same(url, listed)
        val io = (openSegment?.takeIf { !live } ?: open)(url)
        val bytes = try {
            readAllBounded(io, MAX_SEGMENT_BYTES, "the fragment at ${SmoothHls.shown(url)}")
        } finally {
            io.close()
        }
        val target = binding.track
        val source = Fmp4.Track(
            trackId(bytes) ?: target.id, target.timescale, target.handler, target.sampleEntry,
            0, 0, 0, target.sampleEntryBytes,
        )
        return try {
            Fmp4Rewrite.rewriteAll(bytes, source, target, start)
        } catch (refused: Fmp4UnsupportedException) {
            // FFmpeg skips a fragment it cannot open, so the stream plays on past it.
            KiteLog.log("KiteSmooth", "a fragment is skipped: ${refused.message}")
            warningSink(PlaybackWarning.SegmentSkipped(url, refused.message ?: "the fragment cannot be read"))
            throw DashUnsupportedException(refused.message ?: "the fragment cannot be read")
        }
    }

    /** The track id of the first track fragment of [segment], or null when it has none. */
    private fun trackId(segment: ByteArray): Long? {
        val moof = Fmp4.boxes(segment, 0, segment.size).firstOrNull { it.type == "moof" } ?: return null
        val traf = Fmp4.boxes(segment, moof.dataStart, moof.end).firstOrNull { it.type == "traf" } ?: return null
        val tfhd = Fmp4.boxes(segment, traf.dataStart, traf.end).firstOrNull { it.type == "tfhd" } ?: return null
        return Fmp4.u32(segment, tfhd.dataStart + 4)
    }

    /**
     * The manifest fetched again when the newest fragment's length has passed since the last
     * fetch. A failed fetch keeps the manifest as it was, and the next load tries again.
     */
    private suspend fun refreshIfDue() {
        val fetch = refetch ?: return
        if (!manifest.isLive) return
        val now = nowMicros()
        val newest = manifest.streams.firstOrNull { it.chunks.isNotEmpty() }?.let { stream ->
            Fmp4Rewrite.micros(stream.chunks.last().duration, stream.timescale)
        } ?: MIN_REFRESH_MICROS
        if (now - fetchedAtMicros < newest.coerceAtLeast(MIN_REFRESH_MICROS)) return
        fetchedAtMicros = now
        val fresh = try {
            fetch(manifestUrl)
        } catch (failure: Throwable) {
            if (failure is CancellationException) throw failure
            KiteLog.log("KiteSmooth", "the live manifest could not be fetched again: ${failure.message}")
            if (++failedRefreshes == LASTING_REFRESH_FAILURES) warningSink(manifestAway(manifestUrl, failure))
            return
        }
        failedRefreshes = 0
        if (fresh.streams.isNotEmpty()) manifest = fresh
    }

    /** A playlist, an initialization or a fragment written in memory, read under its own address. */
    private class Memory(private val bytes: ByteArray, override val location: String, override val contentType: String?) : MediaIo {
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

        override fun close() {}
    }

    internal companion object {
        /** The name of a track's initialization under its playlist's address. */
        const val INIT: String = "init.mp4"

        /** What the name of a fragment ends in, after its start in the manifest. */
        const val FRAGMENT: String = ".m4s"

        /** The least time between two fetches of a live manifest. */
        const val MIN_REFRESH_MICROS: Long = 500_000
    }
}
