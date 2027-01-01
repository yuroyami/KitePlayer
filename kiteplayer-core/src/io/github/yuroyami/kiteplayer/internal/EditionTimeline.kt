package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.MediaEdition
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.spi.SourceEditionPart
import kotlin.time.Duration.Companion.microseconds

/**
 * The editions of [source] as the caller sees them (#501): each one's length is the sum of the
 * ranges an ordered edition states, or the file's own length for one that is not ordered.
 */
internal fun mediaEditionsOf(source: PlayerMediaSource): List<MediaEdition> =
    source.editions.mapIndexed { index, edition ->
        MediaEdition(
            index = index,
            title = edition.title,
            uid = edition.uid,
            isDefault = edition.isDefault,
            isHidden = edition.isHidden,
            isOrdered = edition.isOrdered,
            duration = if (edition.isOrdered) {
                edition.parts?.sumOf { (it.end.micros - it.start.micros).coerceAtLeast(0L) }?.microseconds
            } else {
                source.duration?.micros?.microseconds
            },
        )
    }

/**
 * The index of the edition that plays from [editions] (#501): [requested] when the media has it,
 * and otherwise the first one the file marks default, or the first one when none is. Null when the
 * media has no editions.
 */
internal fun chosenEdition(editions: List<SourceEdition>, requested: Int?): Int? {
    if (editions.isEmpty()) return null
    if (requested != null && requested in editions.indices) return requested
    return editions.indexOfFirst { it.isDefault }.takeIf { it >= 0 } ?: 0
}

/** How deep the links of one linked edition into another are followed (#501). */
internal const val LINKED_DEPTH_LIMIT: Int = 4

/**
 * One range an ordered edition plays, placed on its timeline (#501): one played chapter, or one
 * range of an edition of another file that a chapter plays whole.
 *
 * [startUs] and [endUs] are times of the file that plays the range, in the engine's time, and the
 * range does not include [endUs]. [atUs] is where the range starts on the timeline.
 */
internal class TimelinePart(
    /** The chapter's name, which for a range of a linked edition is the name of the chapter that links it. */
    val title: String?,
    val isHidden: Boolean,
    /** The segment UID of the file the range is in, or null for the main file. */
    val segmentUid: String?,
    val startUs: Long,
    val endUs: Long,
    val atUs: Long,
    /** The chapter the range is listed in: the ranges of one linked edition share one. */
    val chapter: Int,
    /**
     * The key of the stream run that plays the range, for a stream whose codec changes along it
     * (#706), or null for a range of a file that one open plays whole.
     */
    val key: String? = null,
    /** True for a range of a stream run that a clip ends before the run's open does (#1019). */
    val cut: Boolean = false,
    /** What the file says the chapter is (#1294). */
    val skipType: ChapterSkipType? = null,
) {
    val lengthUs: Long get() = endUs - startUs
}

/**
 * Parts of one file that play on one reading of it, each starting where the one before ends
 * (#501). The engine plays a run as it plays a clip: from [startUs] to [endUs] of its file, with the
 * timeline's time counting from [atUs] at [startUs].
 */
internal class TimelineRun(
    /** The segment UID of the file the run is in, or null for the main file. */
    val segmentUid: String?,
    val startUs: Long,
    val endUs: Long,
    val atUs: Long,
    /** The key of the stream run that plays it, which an open of its own asks for (#706), or null. */
    val key: String? = null,
    /** True when a clip ends the run before its open ends, so the run stops at [endUs] (#1019). */
    val cut: Boolean = false,
) {
    val lengthUs: Long get() = endUs - startUs

    /** Where the timeline's time starts in the run's file: a time of the file less this is a position. */
    val originUs: Long get() = startUs - atUs

    /** The time of the run's file that plays at timeline position [itemUs]. */
    fun fileUsAt(itemUs: Long): Long = itemUs + originUs
}

/**
 * The timeline of the ordered edition at [edition] in the media's editions (#501): the [parts] it
 * plays in order, with no gap between them, and the [runs] that play them.
 */
internal class EditionTimeline(
    /** The ordered edition the timeline plays, or null for the timeline of a stream in runs (#706). */
    val edition: Int?,
    val parts: List<TimelinePart>,
    /** The item that opens each linked file, by its segment UID. */
    val files: Map<String, MediaItem> = emptyMap(),
    /** The main file's streams, which a linked file's tracks are matched against. */
    val mainStreams: List<PlayerStreamInfo> = emptyList(),
    /** The main file's editions as the caller sees them, which stay listed while a linked file plays. */
    val editions: List<MediaEdition> = emptyList(),
    /** The main file's tags, which stay the item's while a linked file plays. */
    val metadata: Map<String, String> = emptyMap(),
    /** True for a live stream's timeline (#706): runs are added at the end, and the last may have no end yet. */
    val growing: Boolean = false,
    /** Where the item's clip starts on the runs laid end to end. The files beside the item count from the start of the whole. */
    val clipFromUs: Long = 0L,
) {
    init {
        require(parts.isNotEmpty()) { "a timeline plays at least one part" }
    }

    /**
     * The parts in runs: two parts share one when one open plays both, which is when they are of
     * the same file and the same stream run, and the second starts where the first ends.
     */
    val runs: List<TimelineRun> = buildList {
        var current: TimelineRun? = null
        for (part in parts) {
            val run = current
            current = if (run != null && run.segmentUid == part.segmentUid && run.key == part.key && run.endUs == part.startUs) {
                TimelineRun(run.segmentUid, run.startUs, part.endUs, run.atUs, run.key, part.cut)
            } else {
                run?.let(::add)
                TimelineRun(part.segmentUid, part.startUs, part.endUs, part.atUs, part.key, part.cut)
            }
        }
        current?.let(::add)
    }

    /** How long the timeline plays, which is the sum of its parts, or [NO_RUN_END] while the last one's end is not known. */
    val lengthUs: Long = parts.last().let { if (it.endUs == NO_RUN_END) NO_RUN_END else it.atUs + it.lengthUs }

    /** The run that plays at [itemUs]: the last one that starts at or before it, the first for a time before zero. */
    fun runAt(itemUs: Long): Int {
        val index = runs.indexOfLast { it.atUs <= itemUs }
        return if (index < 0) 0 else index
    }

    /** True when run [index] is in another file than the main one. */
    fun isLinked(index: Int): Boolean = runs[index].segmentUid != null

    /** True when one open plays runs [a] and [b]: the same file, and the same stream run (#706). */
    fun sameOpen(a: Int, b: Int): Boolean = runs[a].segmentUid == runs[b].segmentUid && runs[a].key == runs[b].key

    /**
     * The item that opens run [index]: its linked file's, or [main] for a run of the main file, which
     * for a stream run asks for the run by its key (#706).
     */
    fun itemFor(index: Int, main: MediaItem): MediaItem {
        val run = runs[index]
        run.segmentUid?.let { files[it] }?.let { return it }
        val key = run.key ?: return main
        return main.copy(demux = main.demux.copy(streamRun = key))
    }

    /**
     * This growing timeline as [listed] lays it out now, or null when the run [listed] plays is not
     * on it (#706). The run [listed] plays ends where that open reaches its end, and each run listed
     * after it is placed after the one before it. A run keeps its index, so a run that leaves the
     * stream's window stays, and a run listed for the first time is added at the end. Returns this
     * timeline when nothing changed.
     */
    fun withRuns(listed: io.github.yuroyami.kiteplayer.spi.SourceRuns): EditionTimeline? {
        val playingKey = listed.runs[listed.playing].key
        val at = parts.indexOfFirst { it.key == playingKey }
        if (at < 0) return null
        val lengths = parts.map { it.endUs }.toMutableList()
        val keys = parts.map { it.key }.toMutableList()
        listed.endsAt?.micros?.takeIf { it > 0L }?.let { lengths[at] = it }
        for (run in listed.runs.drop(listed.playing + 1)) {
            val length = run.duration?.micros?.takeIf { it > 0L } ?: NO_RUN_END
            val index = keys.indexOf(run.key)
            when {
                index > at -> lengths[index] = length
                index < 0 -> {
                    keys += run.key
                    lengths += length
                }
            }
        }
        var atUs = 0L
        val laid = keys.indices.map { index ->
            val old = parts.getOrNull(index)
            val startsAt = if (index <= at) old!!.atUs else atUs
            TimelinePart(null, isHidden = true, segmentUid = null, startUs = 0L, endUs = lengths[index], atUs = startsAt, chapter = index, key = keys[index])
                .also { atUs = if (it.endUs == NO_RUN_END || startsAt == NO_RUN_END) NO_RUN_END else startsAt + it.endUs }
        }
        val changed = laid.size != parts.size || laid.indices.any { laid[it].atUs != parts[it].atUs || laid[it].endUs != parts[it].endUs }
        return if (changed) EditionTimeline(edition, laid, growing = true) else this
    }

    /**
     * One chapter for each chapter of the edition a viewer is shown, at its place on the timeline
     * and named by it. A hidden one plays and is not listed, and the ranges of an edition that a
     * chapter plays whole are that one chapter.
     */
    val chapters: List<Chapter> = buildList {
        var index = 0
        var at = 0
        while (at < parts.size) {
            val first = parts[at]
            var last = at
            while (last + 1 < parts.size && parts[last + 1].chapter == first.chapter) last++
            if (!first.isHidden) {
                add(
                    Chapter(
                        index = index++,
                        start = first.atUs.microseconds,
                        end = (parts[last].atUs + parts[last].lengthUs).microseconds,
                        title = first.title,
                        skipType = first.skipType,
                    ),
                )
            }
            at = last + 1
        }
    }
}

/** The end of a run whose length a live stream has not stated yet (#706). */
internal const val NO_RUN_END: Long = Long.MAX_VALUE

/**
 * The timeline [item] plays from [source], or null when it plays the file plainly (#501): the
 * item's [io.github.yuroyami.kiteplayer.DemuxPolicy.orderedEditions] is false, the chosen edition
 * is not ordered or cannot be played as one, the item has a clip, which names a
 * range of the file, the file is still growing, so its timeline is not known yet, the source cannot
 * seek, so it cannot skip what the edition leaves out, or no part of the edition is in a file the
 * player has.
 *
 * [find] answers the item and the open source of the file that holds a segment UID, or null when no
 * file does. A part it cannot play is left out, and [leftOut] is told once for each segment: no
 * file holds it, or its link leads back to a segment already on the way, or nests deeper than
 * [LINKED_DEPTH_LIMIT]. A part of no length is left out silently.
 */
internal suspend fun editionTimelineOf(
    item: MediaItem,
    source: PlayerMediaSource,
    edition: Int?,
    find: suspend (segmentUid: String) -> Pair<MediaItem, PlayerMediaSource>? = { null },
    leftOut: (PlaybackWarning.EditionPartLeftOut) -> Unit = {},
    missingDetail: () -> String = { "no file the player could read holds this segment" },
): EditionTimeline? {
    if (!item.demux.orderedEditions || item.clip != null || item.growth != null || !source.seekable) return null
    val index = edition ?: return null
    val chosen = source.editions.getOrNull(index) ?: return null
    if (!chosen.isOrdered) return null
    val playlist = chosen.parts ?: return null
    val builder = TimelineBuilder(source, find, leftOut, missingDetail)
    builder.expand(source, null, playlist, setOfNotNull(source.segmentUid), listOf(null to chosen.uid), group = null)
    if (builder.parts.isEmpty()) return null
    return EditionTimeline(
        edition = index,
        parts = builder.parts,
        files = builder.files,
        mainStreams = source.streams,
        editions = mediaEditionsOf(source),
        metadata = source.metadata,
    )
}

/**
 * The timeline of a stream whose codec changes along it, which [listed] lays out (#706), or null:
 * for a live stream with a clip or external audio, for a clip that no run reaches, for a finished stream that does not state the
 * length of a run before its last, and for a live stream that lists no run after the one it plays.
 * A finished stream's last run of no stated length ends at [NO_RUN_END], where its open ends
 * (#1019), and the timeline's length is not known until that run plays. An item's clip is a
 * stretch of the runs laid end to end (#1019): the timeline holds the part of each run inside it,
 * from the clip's start at zero, and a run the clip ends inside is [TimelinePart.cut] there. Each run is a
 * hidden part of its own, from zero to its length in its own open, placed after the runs before it.
 *
 * A live stream's timeline starts at the run its open plays, at zero, so the position does not
 * move, and grows: that run ends where the open reaches its end, and a run whose length is not
 * stated yet ends at [NO_RUN_END].
 */
internal fun streamTimelineOf(item: MediaItem, listed: io.github.yuroyami.kiteplayer.spi.SourceRuns?): EditionTimeline? {
    if (listed == null) return null
    if (listed.live) {
        if (item.clip != null || item.externalAudio.isNotEmpty()) return null
        if (listed.playing == listed.runs.lastIndex) return null
        val endsAt = listed.endsAt?.micros?.takeIf { it > 0L } ?: return null
        val playing = TimelinePart(null, isHidden = true, segmentUid = null, startUs = 0L, endUs = endsAt, atUs = 0L, chapter = 0, key = listed.runs[listed.playing].key)
        return EditionTimeline(edition = null, parts = listOf(playing), growing = true).withRuns(listed)
    }
    // A clip is a stretch of the runs laid end to end (#1019): each run keeps what lies inside it.
    val clipStartUs = item.clip?.start?.inWholeMicroseconds ?: 0L
    val clipEndUs = item.clip?.end?.inWholeMicroseconds ?: NO_RUN_END
    val parts = ArrayList<TimelinePart>()
    var runAtUs = 0L
    for ((index, run) in listed.runs.withIndex()) {
        // The last run needs no length to be placed: it ends where its open ends (#1019).
        val lengthUs = run.duration?.micros?.takeIf { it > 0L }
            ?: if (index == listed.runs.lastIndex) NO_RUN_END else return null
        val runEndUs = if (lengthUs == NO_RUN_END) NO_RUN_END else runAtUs + lengthUs
        val fromUs = maxOf(runAtUs, clipStartUs)
        val untilUs = minOf(runEndUs, clipEndUs)
        if (fromUs < untilUs) {
            parts += TimelinePart(
                null, isHidden = true, segmentUid = null,
                startUs = fromUs - runAtUs + run.startsAtUs,
                endUs = if (untilUs == NO_RUN_END) NO_RUN_END else untilUs - runAtUs + run.startsAtUs,
                atUs = fromUs - clipStartUs,
                chapter = index,
                key = run.key,
                cut = untilUs < runEndUs || run.isCut,
            )
        }
        if (runEndUs == NO_RUN_END) break
        runAtUs = runEndUs
    }
    if (parts.isEmpty()) return null
    return EditionTimeline(edition = null, parts = parts, clipFromUs = clipStartUs)
}

/** The most chapters that the editions of one timeline may hold together, far more than any real file has. */
private const val MAX_TIMELINE_CHAPTERS = 4_096

/** Lays an edition's parts out on its timeline, following its links (#501). */
private class TimelineBuilder(
    private val main: PlayerMediaSource,
    private val find: suspend (String) -> Pair<MediaItem, PlayerMediaSource>?,
    private val leftOut: (PlaybackWarning.EditionPartLeftOut) -> Unit,
    private val missingDetail: () -> String,
) {
    val parts = mutableListOf<TimelinePart>()
    val files = LinkedHashMap<String, MediaItem>()
    private val warned = HashSet<String>()
    private var atUs = 0L
    private var chapters = 0
    private var visited = 0

    /** The chapter a linked edition's ranges are all listed in, named by the chapter that links it. */
    class Group(val chapter: Int, val title: String?, val isHidden: Boolean, val skipType: ChapterSkipType?)

    /**
     * Lays out [playlist], an edition of [file], whose segment UID is [fileUid], or null for the
     * main file. [chain] holds the segments on the way to it, which no link may lead back to, and
     * [open] the editions on the way, each with its segment, this one last.
     */
    suspend fun expand(
        file: PlayerMediaSource,
        fileUid: String?,
        playlist: List<SourceEditionPart>,
        chain: Set<String>,
        open: List<Pair<String?, Long?>>,
        group: Group?,
    ) {
        for (part in playlist) {
            if (++visited > MAX_TIMELINE_CHAPTERS) {
                if (visited == MAX_TIMELINE_CHAPTERS + 1) tell(fileUid ?: main.segmentUid ?: "", part, "its editions hold more than $MAX_TIMELINE_CHAPTERS chapters")
                return
            }
            val link = part.segmentUid?.takeIf { it != file.segmentUid }
            var targetUid = fileUid
            var target = file
            if (link != null) {
                // The main file's own segment is always on the way.
                if (link in chain) {
                    tell(link, part, "the link leads back to a segment already on its way")
                    continue
                }
                val found = find(link)
                if (found == null) {
                    tell(link, part, missingDetail())
                    continue
                }
                val _ = files.getOrPut(link) { found.first }
                targetUid = link
                target = found.second
            }
            val nested = part.segmentEditionUid?.let { uid -> target.editions.firstOrNull { it.uid == uid } }
            if (nested != null) {
                val edition = targetUid to nested.uid
                if (edition in open) {
                    tell(targetUid ?: main.segmentUid ?: "", part, "the link leads back to an edition already on its way")
                    continue
                }
                if (open.size > LINKED_DEPTH_LIMIT) {
                    tell(targetUid ?: main.segmentUid ?: "", part, "its links nest deeper than $LINKED_DEPTH_LIMIT")
                    continue
                }
                val outer = group ?: Group(chapters++, part.title, part.isHidden, part.skipType)
                val inner = nested.parts
                if (nested.isOrdered && inner != null) {
                    expand(target, targetUid, inner, chain + setOfNotNull(target.segmentUid), open + edition, outer)
                } else {
                    // An edition that is no timeline plays the whole file.
                    val length = target.duration?.micros ?: continue
                    val start = target.fromSegmentTime(Pts.Zero).micros
                    add(targetUid, start, start + length, outer.title, outer.isHidden, outer.chapter, outer.skipType)
                }
                continue
            }
            val startUs = target.fromSegmentTime(part.start).micros
            val endUs = target.fromSegmentTime(part.end).micros
            val chapter = group?.chapter ?: chapters++
            add(targetUid, startUs, endUs, group?.title ?: part.title, group?.isHidden ?: part.isHidden, chapter, if (group != null) group.skipType else part.skipType)
        }
    }

    private fun add(segmentUid: String?, startUs: Long, endUs: Long, title: String?, isHidden: Boolean, chapter: Int, skipType: ChapterSkipType?) {
        if (endUs <= startUs) return
        parts += TimelinePart(title, isHidden, segmentUid, startUs, endUs, atUs, chapter, skipType = skipType)
        atUs += endUs - startUs
    }

    private fun tell(segmentUid: String, part: SourceEditionPart, detail: String) {
        if (warned.add(segmentUid)) leftOut(PlaybackWarning.EditionPartLeftOut(segmentUid, part.title, detail))
    }
}
