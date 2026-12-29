@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.MediaClip
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.MediaPart
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.StreamThumbnail
import io.github.yuroyami.kiteplayer.ThumbnailSet
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OpenContext
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerThumbnails
import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.spi.SourceRun
import io.github.yuroyami.kiteplayer.spi.SourceRuns
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/*
 * An item of several files (#1686). Each file is a stream run of the item (#706), so one open plays one file, and the runs do
 * the rest: the timeline, the seeks, the passes over a join and the tracks that go on.
 */

/** One stretch of one file, which one open plays. A file that holds several recordings (#1824) has one for each. */
internal class PartPiece(
    val part: Int,
    /** The run inside the file that plays it, or null for a file that one open plays whole. */
    val innerKey: String?,
    /** Where it starts in its open. */
    val startUs: Long,
    val lengthUs: Long?,
    /** Whether it ends before its open does. */
    val cut: Boolean,
) {
    val key: String = if (innerKey == null) "$PART_KEY$part" else "$PART_KEY$part $innerKey"
}

private const val PART_KEY = "part "

/** The part that [key] names, or the first. */
internal fun partOf(key: String?): Int = key?.removePrefix(PART_KEY)?.substringBefore(' ')?.toIntOrNull() ?: 0

/** What the first open of an item learned of its files. */
internal class PartPlan(val pieces: List<PartPiece>, val places: List<PartPlace>, val chapters: List<Chapter>, val metadata: Map<String, String>) {
    val runs: List<SourceRun> = pieces.map { piece ->
        SourceRun(piece.key, piece.lengthUs?.let(::Pts)).also {
            it.startsAtUs = piece.startUs
            it.isCut = piece.cut
        }
    }
}

/** Where a file lies: from [atUs] of the item it plays from [startUs] of its own time. */
internal class PartPlace(val atUs: Long, val startUs: Long, val lengthUs: Long?)

/** The plans of the items that played last, so that the open of a later file does not read them all again. */
private val plans = atomic<List<Pair<List<PartKey>, PartPlan>>>(emptyList())

/** A file as [plans] knows it, without the app's reader, which the list would keep alive. */
private data class PartKey(val uri: String, val clip: MediaClip?, val title: String?, val hasReader: Boolean)

private fun MediaItem.partKeys(): List<PartKey> = parts.map { PartKey(it.uri, it.clip, it.title, it.io != null) }
private const val PLANS_KEPT = 8

/**
 * This item as the open of its file number [index]. The headers are for the server of the item's own address, as they are for a
 * linked file.
 */
private fun MediaItem.partItem(index: Int, innerKey: String?, reader: MediaIoFactory?): MediaItem {
    val part = parts[index]
    return copy(
        uri = part.uri,
        headers = if (part.uri == uri || sameHttpOrigin(part.uri, uri)) headers else emptyMap(),
        io = reader ?: part.io,
        parts = emptyList(),
        clip = null,
        startPosition = null,
        externalAudio = emptyList(),
        mirrors = emptyList(),
        demux = demux.copy(streamRun = innerKey),
    )
}

/** This item as the open of the file that its reading rules ask for, which [resolveMediaIo] gets a reader for. */
internal fun MediaItem.playedPart(): MediaItem = partItem(partOf(demux.streamRun).coerceIn(parts.indices), innerKey = null, reader = null)

/** Runs [open], which opens the file at [uri], and names that file in every error. */
internal inline fun <T> namingPart(uri: String, open: () -> T): T = try {
    open()
} catch (failure: CancellationException) {
    throw failure
} catch (failure: PlaybackException) {
    throw failure
} catch (failure: Exception) {
    throw PlaybackException(PlaybackError.SourceUnavailable(uri, failure, failure.message))
}

/** Opens the file of [item] that its reading rules ask for, or the first, as one run of the whole item. */
internal suspend fun openPart(
    backend: MediaBackend,
    item: MediaItem,
    context: OpenContext,
    rules: StreamListRules,
    resolve: suspend (MediaItem) -> MediaIo?,
): BackendSession {
    val wantedKey = item.demux.streamRun
    suspend fun open(index: Int, innerKey: String?, reader: MediaIoFactory?, asked: OpenContext): BackendSession {
        val file = item.partItem(index, innerKey, reader)
        return namingPart(file.uri) {
            openStreamOrList(backend, file, asked, StreamListRules(item.parts[index].io, rules.fallbackEncoding), resolve)
        }
    }

    /** An open of a file that is not the one that plays, with a reader of its own. */
    suspend fun openBeside(index: Int, innerKey: String?, readsPackets: Boolean): BackendSession {
        val file = item.partItem(index, innerKey, reader = null)
        val reader = namingPart(file.uri) { resolve(file) }
        return try {
            open(index, innerKey, reader?.let { SessionReader(file.uri, it) { resolve(file) } }, context.copy(firstVariant = null, itemKeys = null, readsPackets = readsPackets))
        } catch (failure: Throwable) {
            val _ = reader?.let { runCatching { it.close() } }
            throw failure
        }
    }

    // The first open reads every file, and an open of a later file knows them from it.
    var kept: BackendSession? = null
    val plan = plans.value.takeIf { wantedKey != null }?.firstOrNull { it.first == item.partKeys() }?.second ?: run {
        val files = ArrayList<PartFile>()
        try {
            for (index in item.parts.indices) {
                val plays = wantedKey == null && index == 0
                val session = if (plays) open(0, null, item.io, context) else openBeside(index, null, readsPackets = false)
                if (plays) kept = session
                try {
                    files += readFile(item.parts[index], session.source, isLast = index == item.parts.lastIndex)
                } finally {
                    if (!plays) session.close()
                }
            }
            planOf(item.parts, files).also { made ->
                val keys = item.partKeys()
                plans.update { known -> (listOf(keys to made) + known.filterNot { it.first == keys }).take(PLANS_KEPT) }
            }
        } catch (failure: Throwable) {
            val _ = runCatching { kept?.close() }
            throw failure
        }
    }
    val playing = plan.pieces.indexOfFirst { it.key == wantedKey }.coerceAtLeast(0)
    val piece = plan.pieces[playing]
    var session = kept
    try {
        val inner = session?.source?.streamRuns
        if (session != null && piece.innerKey != inner?.let { it.runs[it.playing].key }) {
            // The clip of the first file starts in a later recording of it. The reader went with the first open.
            session.close()
            session = null
            kept = null
            session = openBeside(piece.part, piece.innerKey, context.readsPackets)
        }
        val opened = session ?: open(piece.part, piece.innerKey, item.io, context)
        session = opened
        return PartSession(opened, plan, playing) { index -> openBeside(index, null, readsPackets = true) }
    } catch (failure: Throwable) {
        val _ = runCatching { session?.close() }
        throw failure
    }
}

/** What one open told of a file: its stretches, one after the other, before a clip of the file cuts them. */
private class PartFile(val pieces: List<Pair<String?, Long?>>, val chapters: List<Chapter>, val metadata: Map<String, String>)

private fun readFile(part: MediaPart, source: PlayerMediaSource, isLast: Boolean): PartFile {
    val inner = source.streamRuns?.takeIf { !it.live }
    val pieces = inner?.runs?.map { it.key to it.duration?.micros?.takeIf { length -> length > 0L } }
        ?: listOf(null to source.duration?.micros?.takeIf { it > 0L })
    // The next file starts where this one ends, so only the last one can go without a length.
    val endsItself = part.clip?.end != null && inner == null
    val unknown = pieces.indexOfFirst { it.second == null }
    if (source.realTime || source.liveWindow != null || unknown >= 0 && !endsItself && !(isLast && unknown == pieces.lastIndex)) {
        throw PlaybackException(PlaybackError.NotMedia(part.uri, "it does not state its length, so what follows it has no place"))
    }
    part.clip?.let { clip ->
        val whole = pieces.sumOf { it.second ?: return@let }
        refuseClipPastTheEnd(clip, whole, durationIsEstimate = false)
    }
    return PartFile(pieces, source.chapters, source.metadata)
}

private fun planOf(parts: List<MediaPart>, files: List<PartFile>): PartPlan {
    val pieces = ArrayList<PartPiece>()
    val places = ArrayList<PartPlace>()
    val chapters = ArrayList<Chapter>()
    var atUs = 0L
    for ((index, file) in files.withIndex()) {
        val part = parts[index]
        val fromUs = part.clip.startUs
        val untilUs = part.clip.endUs
        val startsAtUs = atUs
        var fileUs = 0L
        for ((innerKey, length) in file.pieces) {
            val endUs = length?.let { fileUs + it } ?: NO_CLIP_END
            val begin = maxOf(fromUs, fileUs)
            val end = minOf(untilUs, endUs)
            if (begin < end) {
                val lengthUs = if (end == NO_CLIP_END) null else end - begin
                pieces += PartPiece(index, innerKey, begin - fileUs, lengthUs, cut = end < endUs)
                atUs += lengthUs ?: 0L
            }
            if (endUs == NO_CLIP_END) break
            fileUs = endUs
        }
        val lengthUs = (atUs - startsAtUs).takeIf { pieces.lastOrNull()?.lengthUs != null }
        places += PartPlace(startsAtUs, fromUs, lengthUs)
        if (part.title != null) {
            chapters += Chapter(chapters.size, startsAtUs.microseconds, lengthUs?.let { (startsAtUs + it).microseconds }, part.title)
        } else {
            for (own in file.chapters.inClip(fromUs, lengthUs?.let { fromUs + it })) {
                chapters += own.copy(index = chapters.size, start = own.start + startsAtUs.microseconds, end = own.end?.plus(startsAtUs.microseconds))
            }
        }
    }
    return PartPlan(pieces, places, chapters, files.first().metadata)
}

/** The parts behind this source, or null when it plays one file. */
internal val PlayerMediaSource.partSource: PartSource?
    get() = when (this) {
        is ExternalAudioSource -> main as? PartSource
        else -> this as? PartSource
    }

private class PartSession(private val file: BackendSession, plan: PartPlan, playing: Int, openPart: suspend (Int) -> BackendSession) : BackendSession by file {
    override val source: PartSource = PartSource(file.source, plan, playing, openPart)

    override fun close() {
        try {
            source.closePictures()
        } finally {
            file.close()
        }
    }
}

/**
 * One file of an item of several, as run [playing] of the item. It cannot record, because a recording holds one file's packets, and
 * the editions inside a file are not the item's.
 */
internal class PartSource(private val file: PlayerMediaSource, private val plan: PartPlan, playing: Int, openPart: suspend (Int) -> BackendSession) :
    PlayerMediaSource by file {
    override val streamRuns: SourceRuns = SourceRuns(plan.runs, playing, endsAt = null, live = false)

    /** The item is what its first file says it is. */
    override val metadata: Map<String, String> get() = plan.metadata
    override val editions: List<SourceEdition> get() = emptyList()
    override val segmentUid: String? get() = null
    override val suggestedStart: Duration? get() = null

    private val pictures: PartThumbnails? = file.thumbnails?.let { PartThumbnails(it, plan, plan.pieces[playing].part, openPart) }
    override val thumbnails: PlayerThumbnails? get() = pictures

    /** The chapters of the whole item, which a clip of the item cuts. */
    fun chaptersIn(clip: MediaClip?): List<Chapter> {
        if (clip == null) return plan.chapters
        cutChapters?.takeIf { it.first == clip }?.let { return it.second }
        return plan.chapters.inClip(clip.startUs, clip.end?.inWholeMicroseconds).also { cutChapters = clip to it }
    }

    private var cutChapters: Pair<MediaClip, List<Chapter>>? = null

    fun closePictures() {
        pictures?.close()
    }
}

/** The seek bar pictures of an item of several files, each file's from an open of its own. One such open is kept. */
private class PartThumbnails(
    private val playing: PlayerThumbnails,
    private val plan: PartPlan,
    private val playingPart: Int,
    private val openPart: suspend (Int) -> BackendSession,
) : PlayerThumbnails {
    override val set: ThumbnailSet get() = playing.set
    override val newestOnly: Boolean get() = true

    private val lock = Mutex()
    private val closed = atomic(false)
    private var beside: Pair<Int, BackendSession>? = null

    override suspend fun at(position: Pts): StreamThumbnail? {
        val index = plan.places.indexOfLast { it.atUs <= position.micros }.takeIf { it >= 0 } ?: return null
        val place = plan.places[index]
        val fileUs = position.micros - place.atUs + place.startUs
        lock.lock()
        try {
            val pictures = if (index == playingPart) playing else sessionOf(index)?.source?.thumbnails
            val picture = pictures?.at(Pts(fileUs)) ?: return null
            val endUs = place.lengthUs?.let { place.startUs + it } ?: Long.MAX_VALUE
            fun onItem(time: Duration) = (time.inWholeMicroseconds.coerceIn(place.startUs, endUs) - place.startUs + place.atUs).microseconds
            return StreamThumbnail(
                image = picture.image, mimeType = picture.mimeType, x = picture.x, y = picture.y, width = picture.width, height = picture.height,
                start = onItem(picture.start), end = onItem(picture.end),
            )
        } finally {
            lock.unlock()
            releaseIfClosed()
        }
    }

    /** Called with the lock held. A file that is gone has no pictures, and playback says so when it gets there. */
    private suspend fun sessionOf(index: Int): BackendSession? {
        if (closed.value) return null
        beside?.takeIf { it.first == index }?.let { return it.second }
        beside?.second?.close()
        beside = null
        return try {
            openPart(index).also { beside = index to it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** Never waits: an ask that still works closes what it holds itself. */
    fun close() {
        closed.value = true
        releaseIfClosed()
    }

    private fun releaseIfClosed() {
        if (!closed.value || !lock.tryLock()) return
        try {
            beside?.second?.close()
            beside = null
        } finally {
            lock.unlock()
        }
    }
}

/** Whether [check] holds for an address that this item reads: its own, or that of one of its files. */
internal inline fun MediaItem.readsAny(check: (uri: String) -> Boolean): Boolean =
    if (parts.isEmpty()) check(uri) else parts.any { check(it.uri) }

/** Whether everything that this item reads is a plain file on this device. */
internal fun MediaItem.isOnTheDevice(): Boolean =
    if (parts.isEmpty()) io == null && isOnTheDevice(uri) else parts.all { it.io == null && isOnTheDevice(it.uri) }

/** This item with the quality left open. */
internal fun MediaItem.withoutVariant(): MediaItem =
    if (demux.variant == null) this else copy(demux = demux.copy(variant = null))

/** The address whose server a wait for the network is for. */
internal fun MediaItem.awaitedAddress(): String = parts.firstOrNull { readsOverNetwork(it.uri) }?.uri ?: uri
